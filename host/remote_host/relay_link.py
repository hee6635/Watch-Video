"""집 밖 연결: 중계 서버(집에 둔 S21 등)에 PC를 등록하고 계속 연결해 둡니다.

- 등록: 중계 서버 주소 + 등록 코드 → 토큰과 서버 인증서 지문(SHA-256)을 저장
- 이후 항상 그 인증서만 신뢰 (가짜 서버 차단), 연결이 끊기면 자동 재연결
- 보는 기기가 접속하면 새 연결을 열어 기존 화면/입력 세션(handle_viewer)에 그대로 넘김
"""
import asyncio
import json
import logging
import secrets
import socket

import aiohttp

log = logging.getLogger(__name__)

RELAY_PORT = 8770


def normalize(address: str) -> str:
    h = address.strip()
    for p in ("wss://", "https://", "ws://", "http://"):
        if h.startswith(p):
            h = h[len(p):]
    h = h.split("/")[0]
    if ":" not in h.rsplit("]", 1)[-1]:
        h = f"{h}:{RELAY_PORT}"
    return f"wss://{h}"


class RelayLink:
    def __init__(self, hub):
        self.hub = hub
        self.connected = False
        self.error = None
        self._wake = asyncio.Event()
        self._ws = None

    # ---- 설정 ---------------------------------------------------------
    @property
    def cfg(self):
        return self.hub.config.data.get("relay")

    def state(self):
        c = self.cfg
        if not c:
            return {"configured": False}
        fp = c["fp"]
        return {
            "configured": True,
            "url": c["url"],
            "fp": " ".join(fp[i:i + 4] for i in range(0, 16, 4)).upper(),
            "connected": self.connected,
            "error": self.error,
        }

    def _fp(self):
        return aiohttp.Fingerprint(bytes.fromhex(self.cfg["fp"]))

    async def pair(self, address, code):
        """성공하면 None, 실패하면 오류 메시지"""
        url = normalize(address)
        try:
            async with aiohttp.ClientSession(timeout=aiohttp.ClientTimeout(total=15)) as s:
                async with s.ws_connect(url, ssl=False) as ws:
                    der = ws.get_extra_info("ssl_object").getpeercert(binary_form=True)
                    await ws.send_json({"t": "relay_pair", "code": code.strip(), "name": socket.gethostname()})
                    msg = await ws.receive(timeout=10)
                    m = json.loads(msg.data) if msg.type == aiohttp.WSMsgType.TEXT else {}
        except Exception as e:
            return f"중계 서버에 연결할 수 없어요. 주소와 포트포워딩을 확인해주세요. ({e})"
        if m.get("t") != "relay_paired":
            return m.get("message") or "등록에 실패했어요."
        import hashlib
        with self.hub.config.lock:
            self.hub.config.data["relay"] = {
                "url": url,
                "token": m["token"],
                "fp": hashlib.sha256(der).hexdigest(),
                "host_id": secrets.token_hex(8),
            }
            self.hub.config.save()
        self.error = None
        self._wake.set()
        log.info("중계 서버 등록: %s", url)
        return None

    async def remove(self):
        with self.hub.config.lock:
            self.hub.config.data.pop("relay", None)
            self.hub.config.save()
        if self._ws is not None:
            await self._ws.close()
        self.connected = False
        self.error = None
        self.hub.notify()

    # ---- 연결 유지 ----------------------------------------------------
    async def run(self):
        backoff = 1
        while True:
            cfg = self.cfg
            if not cfg:
                self._wake.clear()
                await self._wake.wait()
                continue
            unauthorized = False
            try:
                async with aiohttp.ClientSession() as s:
                    async with s.ws_connect(cfg["url"], ssl=self._fp(), heartbeat=20) as ws:
                        self._ws = ws
                        await ws.send_json({"t": "host", "token": cfg["token"], "id": cfg["host_id"],
                                            "name": socket.gethostname(), "kind": "pc"})
                        async for msg in ws:
                            if msg.type != aiohttp.WSMsgType.TEXT:
                                continue
                            m = json.loads(msg.data)
                            t = m.get("t")
                            if t == "registered":
                                self.connected, self.error, backoff = True, None, 1
                                log.info("중계 서버에 연결됨")
                                self.hub.notify()
                            elif t == "incoming":
                                asyncio.ensure_future(self._accept(cfg, m.get("sid")))
                            elif t == "error":
                                self.error = m.get("message")
                                unauthorized = m.get("code") == "unauthorized"
            except asyncio.CancelledError:
                raise
            except aiohttp.ServerFingerprintMismatch:
                self.error = "중계 서버 인증서가 등록할 때와 달라요. (다른 서버이거나 S21 앱을 다시 설치했다면 다시 등록하세요)"
            except Exception as e:
                self.error = f"중계 서버에 연결할 수 없어요 ({type(e).__name__})"
            finally:
                self._ws = None
                if self.connected:
                    log.info("중계 서버 연결 끊김")
                self.connected = False
                self.hub.notify()
            if unauthorized:
                # 등록이 해제됨 — 다시 등록할 때까지 대기
                self._wake.clear()
                await self._wake.wait()
                continue
            try:
                await asyncio.wait_for(self._wake.wait(), backoff)
                self._wake.clear()
            except asyncio.TimeoutError:
                pass
            backoff = min(backoff * 2, 30)

    async def _accept(self, cfg, sid):
        from .server import handle_viewer
        try:
            async with aiohttp.ClientSession() as s:
                async with s.ws_connect(cfg["url"], ssl=self._fp(), heartbeat=20,
                                        max_msg_size=1 << 20) as ws:
                    await ws.send_json({"t": "accept", "token": cfg["token"], "sid": sid})
                    msg = await ws.receive(timeout=10)
                    if msg.type != aiohttp.WSMsgType.TEXT or json.loads(msg.data).get("t") != "connected":
                        return
                    await handle_viewer(self.hub, ws)
        except Exception:
            log.exception("중계 연결 처리 오류")
