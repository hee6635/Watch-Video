"""HTTP + WebSocket 서버.

/            폰에서 여는 조작 화면 (web/)
/ws          화면 스트림 + 입력 (토큰 또는 페어링 코드로 인증)
/admin       PC에서만 열리는 관리 페이지 (127.0.0.1 + 비밀 키)
"""
import asyncio
import json
import logging
import secrets
import socket
import time
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from aiohttp import WSMsgType, web

from . import phone_relay
from .capture import QUALITY, diff_box, encode_frame, make_capturer

log = logging.getLogger(__name__)

HERE = Path(__file__).resolve().parent
WEB_DIR = HERE / "web"
ADMIN_HTML = HERE / "admin.html"
MAX_INFLIGHT = 2


def _num(v, default=0.0, lo=None, hi=None):
    try:
        v = float(v)
    except (TypeError, ValueError):
        return default
    if v != v:  # NaN
        return default
    if lo is not None:
        v = max(lo, v)
    if hi is not None:
        v = min(hi, v)
    return v


def local_addresses():
    addrs = set()
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            addrs.add(info[4][0])
    except OSError:
        pass
    try:  # 기본 경로의 IP
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            addrs.add(s.getsockname()[0])
    except OSError:
        pass
    addrs.discard("127.0.0.1")
    return sorted(addrs, key=lambda a: (not a.startswith("192.168."), a))


class Hub:
    """서버 전체 상태. 트레이(다른 스레드)에서도 사용합니다."""

    def __init__(self, config, auth, input_ctl, port):
        self.config = config
        self.auth = auth
        self.input = input_ctl
        self.port = port
        # 관리 페이지 키는 저장해 두고 계속 사용 (다시 실행해도 열린 탭이 그대로 동작)
        with config.lock:
            key = config.data.get("admin_key")
            if not key:
                key = secrets.token_urlsafe(16)
                config.data["admin_key"] = key
                config.save()
        self.admin_key = key
        self.sessions = set()
        self.phones = {}          # device_id -> PhoneLink (폰 → PC 화면 공유)
        self.phone_viewers = set()
        self.relay = None          # RelayLink (집 밖 연결용 중계 서버)
        self.power = None          # PowerKeeper (절전 방지/깨우기)
        self.loop: asyncio.AbstractEventLoop | None = None
        self.listeners = []

    def admin_url(self):
        return f"http://127.0.0.1:{self.port}/admin?k={self.admin_key}"

    def phone_url(self):
        return f"http://127.0.0.1:{self.port}/phone?k={self.admin_key}"

    def notify(self):
        for fn in list(self.listeners):
            try:
                fn()
            except Exception:
                pass

    def connected_names(self):
        return [s.device["name"] for s in list(self.sessions)]

    def disconnect_device(self, device_id):
        """다른 스레드에서 호출 가능."""
        def _do():
            for s in list(self.sessions):
                if s.device["id"] == device_id:
                    asyncio.ensure_future(s.ws.close(code=4001, message=b"revoked"))
            link = self.phones.get(device_id)
            if link:
                asyncio.ensure_future(link.ws.close(code=4001, message=b"revoked"))
        if self.loop:
            self.loop.call_soon_threadsafe(_do)


class Session:
    def __init__(self, hub: Hub, ws: web.WebSocketResponse, device):
        self.hub = hub
        self.ws = ws
        self.device = device
        self.input = hub.input
        self.executor = ThreadPoolExecutor(1, thread_name_prefix="capture")
        self.capturer = None
        self.monitors = []
        self.monitor = 0
        self.quality = "medium"
        self.fps = 24
        self.rect = None
        self.force = True
        self.last_raw = None
        self.last_sig = None
        self.last_cur = None
        self.inflight = 0
        self.ack = asyncio.Event()

    # ---- 캡처 스레드 --------------------------------------------------
    def _init_capture(self):
        self.capturer = make_capturer()
        self.monitors = self.capturer.monitors()
        self.rect = self.monitors[0]
        return self.monitors

    def _frame(self):
        mons = self.capturer.monitors()
        if mons != self.monitors:
            self.monitors = mons
            self.force = True
        idx = min(self.monitor, len(mons) - 1)
        rect = mons[idx]
        self.rect = rect
        size, raw = self.capturer.grab(rect)
        ncur = self._norm_cursor(*self.input.get_cursor_pos())
        sig = (idx, self.quality, size)
        box = None
        if not self.force and sig == self.last_sig and self.last_raw is not None:
            box = diff_box(self.last_raw, raw, *size)
            if box is None:  # 화면은 그대로 — 커서만 움직였으면 커서 위치만 보냄
                if ncur != self.last_cur:
                    self.last_cur = ncur
                    return None, {"type": "cursor", "cx": ncur[0], "cy": ncur[1]}
                return None
        self.force = False
        self.last_sig, self.last_raw, self.last_cur = sig, raw, ncur
        jpeg, w, h, (dx, dy, dw, dh) = encode_frame(size, raw, self.quality, box)
        info = {"type": "frame", "w": w, "h": h, "x": dx, "y": dy, "pw": dw, "ph": dh,
                "full": (dw, dh) == (w, h), "cx": ncur[0], "cy": ncur[1],
                "monitor": idx, "bytes": len(jpeg)}
        return jpeg, info

    def _norm_cursor(self, x, y):
        r = self.rect
        return (round((x - r["left"]) / r["width"], 5), round((y - r["top"]) / r["height"], 5))

    # ---- 스트림 -------------------------------------------------------
    async def _stream(self):
        loop = asyncio.get_running_loop()
        while not self.ws.closed:
            while self.inflight >= MAX_INFLIGHT:
                self.ack.clear()
                try:
                    await asyncio.wait_for(self.ack.wait(), 3)
                except asyncio.TimeoutError:
                    self.inflight = 0
            t0 = loop.time()
            res = await loop.run_in_executor(self.executor, self._frame)
            if res:
                jpeg, info = res
                await self.ws.send_str(json.dumps(info))
                if jpeg is not None:
                    await self.ws.send_bytes(jpeg)
                    self.inflight += 1
            await asyncio.sleep(max(0.01, 1 / self.fps - (loop.time() - t0)))

    async def run(self):
        loop = asyncio.get_running_loop()
        try:
            monitors = await loop.run_in_executor(self.executor, self._init_capture)
        except Exception as e:
            log.exception("화면 캡처 초기화 실패")
            await self.ws.send_json({"type": "error", "message": f"화면 캡처 실패: {e}"})
            await self.ws.close()
            return
        await self.ws.send_json({
            "type": "welcome",
            "device": self.device["name"],
            "host": socket.gethostname(),
            "monitors": [{"index": i, "width": m["width"], "height": m["height"]}
                         for i, m in enumerate(monitors)],
        })
        self.hub.sessions.add(self)
        if self.hub.power:
            self.hub.power.refresh()   # 보는 동안 화면이 꺼지지 않게
            await self.ws.send_json(self.hub.power.state())
        self.hub.notify()
        log.info("연결됨: %s", self.device["name"])
        stream = asyncio.ensure_future(self._stream())
        try:
            async for msg in self.ws:
                if msg.type == WSMsgType.TEXT:
                    try:
                        self.handle(json.loads(msg.data))
                    except Exception:
                        log.exception("메시지 처리 오류")
                elif msg.type == WSMsgType.ERROR:
                    break
        finally:
            stream.cancel()
            try:
                await stream
            except (asyncio.CancelledError, Exception):
                pass
            self.hub.sessions.discard(self)
            if self.hub.power:
                self.hub.power.refresh()
            self.executor.shutdown(wait=False)
            self.hub.notify()
            log.info("연결 끊김: %s", self.device["name"])

    # ---- 입력 ---------------------------------------------------------
    def _to_screen(self, nx, ny):
        r = self.rect
        x = r["left"] + _num(nx, 0, 0, 1) * (r["width"] - 1)
        y = r["top"] + _num(ny, 0, 0, 1) * (r["height"] - 1)
        return x, y

    def _move_if(self, d):
        if "x" in d and "y" in d:
            self.input.move_abs(*self._to_screen(d["x"], d["y"]))

    def _echo_cursor(self, seq=None):
        """입력 직후 커서 위치를 바로 알려줌 (화면 사진을 기다리지 않게)"""
        cx, cy = self._norm_cursor(*self.input.get_cursor_pos())
        msg = {"type": "cursor", "cx": cx, "cy": cy}
        if seq is not None:
            msg["seq"] = seq
        asyncio.ensure_future(self.ws.send_str(json.dumps(msg)))

    def handle(self, d):
        t = d.get("type")
        inp = self.input
        if t == "ack":
            self.inflight = max(0, self.inflight - 1)
            self.ack.set()
        elif t == "settings":
            if "monitor" in d:
                self.monitor = int(_num(d["monitor"], 0, 0, 16))
            if d.get("quality") in QUALITY:
                self.quality = d["quality"]
            if "fps" in d:
                self.fps = _num(d["fps"], 15, 2, 30)
            self.force = True
        elif t == "refresh":
            self.force = True
        elif t == "mouse_move":
            self._move_if(d)
            self._echo_cursor(d.get("seq"))
        elif t == "mouse_rel":
            r = self.rect
            cx, cy = inp.get_cursor_pos()
            x = cx + _num(d.get("dx"), 0, -1, 1) * r["width"]
            y = cy + _num(d.get("dy"), 0, -1, 1) * r["height"]
            x = min(max(x, r["left"]), r["left"] + r["width"] - 1)
            y = min(max(y, r["top"]), r["top"] + r["height"] - 1)
            inp.move_abs(x, y)
            self._echo_cursor(d.get("seq"))
        elif t == "button":
            self._move_if(d)
            inp.button(str(d.get("button", "left")), bool(d.get("down")))
        elif t == "click":
            self._move_if(d)
            inp.click(str(d.get("button", "left")), int(_num(d.get("count"), 1, 1, 3)))
        elif t == "scroll":
            self._move_if(d)
            inp.scroll(_num(d.get("dy"), 0, -20, 20), _num(d.get("dx"), 0, -20, 20))
        elif t == "key":
            down = d.get("down")
            inp.key(str(d.get("key", "")), None if down is None else bool(down))
        elif t == "combo":
            keys = [str(k) for k in d.get("keys", [])][:6]
            inp.combo(keys)
        elif t == "text":
            inp.text(str(d.get("text", ""))[:2000])
        elif t == "power_set" and self.hub.power:
            self.hub.power.update(d)
            state = json.dumps(self.hub.power.state())
            for s in list(self.hub.sessions):   # 다른 폰에도 바뀐 설정 표시
                asyncio.ensure_future(s.ws.send_str(state))
        elif t == "power_nudge" and self.hub.power:
            self.hub.power.nudge_now()


# ---- 핸들러 -------------------------------------------------------------
async def ws_handler(request):
    hub: Hub = request.app["hub"]
    ws = web.WebSocketResponse(heartbeat=20, max_msg_size=1 << 20)
    await ws.prepare(request)
    await handle_viewer(hub, ws)
    return ws


async def handle_viewer(hub, ws):
    """보는 기기 하나와의 연결 (같은 와이파이 직접 연결, 중계 서버 연결 모두 이 함수)"""
    try:
        msg = await asyncio.wait_for(ws.receive(), 15)
        data = json.loads(msg.data) if msg.type == WSMsgType.TEXT else {}
    except (asyncio.TimeoutError, ValueError):
        await ws.close()
        return

    device = None
    if data.get("type") == "pair":
        device, token_or_err = hub.auth.pair(str(data.get("code", "")), str(data.get("name", "")))
        if not device:
            await asyncio.sleep(1)  # 무차별 대입 지연
            await ws.send_json({"type": "auth_fail", "reason": "bad_code", "message": token_or_err})
            await ws.close()
            return
        await ws.send_json({"type": "paired", "token": token_or_err, "device_id": device["id"]})
        log.info("새 기기 페어링: %s", device["name"])
    elif data.get("type") == "hello":
        device = hub.auth.verify(data.get("token"))
        if not device:
            await asyncio.sleep(0.5)
            await ws.send_json({"type": "auth_fail", "reason": "unknown_device",
                                "message": "이 폰은 PC에 등록되어 있지 않아요. 다시 페어링해주세요."})
            await ws.close()
            return
    else:
        await ws.close()
        return

    await Session(hub, ws, device).run()


def _check_admin(request):
    hub: Hub = request.app["hub"]
    if request.remote not in ("127.0.0.1", "::1"):
        raise web.HTTPForbidden(text="PC에서만 열 수 있어요")
    key = request.query.get("k") or request.headers.get("X-Admin-Key", "")
    if not secrets.compare_digest(key, hub.admin_key):
        raise web.HTTPForbidden(text="잘못된 키")
    return hub


def _admin_state(hub: Hub):
    code, remaining = hub.auth.pairing_status()
    return {
        "pairing_code": code,
        "pairing_remaining": remaining,
        "devices": hub.auth.devices(),
        "connected": [{"id": s.device["id"], "name": s.device["name"]} for s in hub.sessions],
        "phones": [{"id": k, "name": v.device["name"], "model": v.model} for k, v in hub.phones.items()],
        "phone_url": hub.phone_url(),
        "relay": hub.relay.state() if hub.relay else None,
        "urls": [f"http://{a}:{hub.port}" for a in local_addresses()],
        "now": int(time.time()),
    }


async def admin_page(request):
    _check_admin(request)
    return web.FileResponse(ADMIN_HTML, headers={"Cache-Control": "no-store"})


async def admin_state(request):
    return web.json_response(_admin_state(_check_admin(request)))


async def admin_action(request):
    hub = _check_admin(request)
    body = await request.json()
    action = body.get("action")
    if action == "pair":
        hub.auth.start_pairing()
    elif action == "stop_pair":
        hub.auth.stop_pairing()
    elif action == "relay_pair":
        err = await hub.relay.pair(str(body.get("address", "")), str(body.get("code", "")))
        if err:
            return web.json_response({**_admin_state(hub), "error": err})
    elif action == "relay_remove":
        await hub.relay.remove()
    elif action == "revoke":
        if hub.auth.revoke(str(body.get("id"))):
            hub.disconnect_device(str(body.get("id")))
    return web.json_response(_admin_state(hub))


async def phone_page(request):
    _check_admin(request)
    return web.FileResponse(WEB_DIR / "phone.html", headers={"Cache-Control": "no-store"})


async def phone_view_ws(request):
    hub = _check_admin(request)
    return await phone_relay.viewer_ws_handler(request, hub)


async def index(request):
    return web.FileResponse(WEB_DIR / "index.html", headers={"Cache-Control": "no-cache"})


@web.middleware
async def no_cache(request, handler):
    resp = await handler(request)
    if request.path.startswith("/static/"):
        resp.headers["Cache-Control"] = "no-cache"
    return resp


def make_app(hub: Hub):
    app = web.Application(middlewares=[no_cache])
    app["hub"] = hub
    app.router.add_get("/", index)
    app.router.add_get("/ws", ws_handler)
    app.router.add_get("/admin", admin_page)
    app.router.add_get("/admin/api/state", admin_state)
    app.router.add_post("/admin/api/action", admin_action)
    app.router.add_get("/phone", phone_page)
    app.router.add_get("/phone/ws", phone_relay.phone_ws_handler)
    app.router.add_get("/phone/view", phone_view_ws)
    app.router.add_static("/static/", WEB_DIR)
    return app


async def serve(hub: Hub, host="0.0.0.0", stop_event: asyncio.Event | None = None, on_started=None):
    hub.loop = asyncio.get_running_loop()
    runner = web.AppRunner(make_app(hub))
    await runner.setup()
    site = web.TCPSite(runner, host, hub.port)
    await site.start()
    if on_started:
        on_started()
    log.info("서버 시작: 포트 %s  /  폰에서 접속: %s", hub.port,
             ", ".join(f"http://{a}:{hub.port}" for a in local_addresses()) or "(IP 확인 불가)")
    from .relay_link import RelayLink
    hub.relay = RelayLink(hub)
    relay_task = asyncio.ensure_future(hub.relay.run())
    log.info("관리 페이지 (이 PC에서만): %s", hub.admin_url())
    log.info("내 폰 화면 보기 (이 PC에서만): %s", hub.phone_url())
    try:
        await (stop_event or asyncio.Event()).wait()
    finally:
        relay_task.cancel()
        await runner.cleanup()
