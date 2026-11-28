"""폰 → PC 화면 공유 중계.

안드로이드 앱이 /phone/ws 로 접속해 JPEG 화면을 보내고,
PC 브라우저(/phone 페이지)가 /phone/view 로 접속해 화면을 보고 입력을 보냅니다.
보는 사람이 없으면 폰에 viewers=0 을 알려 캡처를 멈추게 합니다 (배터리 절약).
"""
import asyncio
import json
import logging

from aiohttp import WSMsgType, web

log = logging.getLogger(__name__)

# PC 브라우저 → 폰 으로 넘겨도 되는 메시지
VIEWER_TO_PHONE = {"ack", "tap", "longpress", "swipe", "scroll", "global", "text", "key", "refresh"}


class PhoneLink:
    def __init__(self, device, ws, model):
        self.device = device
        self.ws = ws
        self.model = model
        self.screen = None  # 마지막 frame 정보


class Viewer:
    def __init__(self, ws, device_id):
        self.ws = ws
        self.device_id = device_id


def _target(hub, viewer):
    if viewer.device_id in hub.phones:
        return hub.phones[viewer.device_id]
    return next(iter(hub.phones.values()), None)


async def _safe_send(ws, data):
    try:
        if isinstance(data, bytes):
            await ws.send_bytes(data)
        else:
            await ws.send_str(data)
    except Exception:
        pass


async def _broadcast_state(hub):
    """뷰어에게 접속된 폰 목록, 폰에게 보는 사람 수를 알림."""
    phones = [{"id": k, "name": v.device["name"], "model": v.model} for k, v in hub.phones.items()]
    for v in list(hub.phone_viewers):
        t = _target(hub, v)
        await _safe_send(v.ws, json.dumps({
            "type": "phones", "phones": phones, "current": t.device["id"] if t else None}))
    for link in list(hub.phones.values()):
        n = sum(1 for v in hub.phone_viewers if _target(hub, v) is link)
        await _safe_send(link.ws, json.dumps({"type": "viewers", "count": n}))
    hub.notify()


async def phone_ws_handler(request):
    hub = request.app["hub"]
    ws = web.WebSocketResponse(heartbeat=20, max_msg_size=8 << 20)
    await ws.prepare(request)
    try:
        msg = await asyncio.wait_for(ws.receive(), 15)
        hello = json.loads(msg.data) if msg.type == WSMsgType.TEXT else {}
    except (asyncio.TimeoutError, ValueError):
        await ws.close()
        return ws
    device = hub.auth.verify(hello.get("token")) if hello.get("type") == "phone_hello" else None
    if not device:
        await asyncio.sleep(0.5)
        await ws.send_json({"type": "auth_fail", "reason": "unknown_device",
                            "message": "PC에 등록되지 않은 폰이에요. 다시 페어링해주세요."})
        await ws.close()
        return ws

    old = hub.phones.get(device["id"])
    if old:
        await old.ws.close()
    link = PhoneLink(device, ws, str(hello.get("model", ""))[:60])
    hub.phones[device["id"]] = link
    log.info("폰 화면 공유 연결: %s (%s)", device["name"], link.model)
    await ws.send_json({"type": "ready", "pc": request.app.get("hostname", "")})
    await _broadcast_state(hub)
    try:
        async for msg in ws:
            if msg.type == WSMsgType.TEXT:
                try:
                    data = json.loads(msg.data)
                except ValueError:
                    continue
                if data.get("type") == "frame":
                    link.screen = data
                out = msg.data
            elif msg.type == WSMsgType.BINARY:
                out = msg.data
            else:
                break
            for v in list(hub.phone_viewers):
                if _target(hub, v) is link:
                    await _safe_send(v.ws, out)
    finally:
        if hub.phones.get(device["id"]) is link:
            del hub.phones[device["id"]]
        log.info("폰 화면 공유 끊김: %s", device["name"])
        await _broadcast_state(hub)
    return ws


async def viewer_ws_handler(request, hub):
    ws = web.WebSocketResponse(heartbeat=20, max_msg_size=1 << 20)
    await ws.prepare(request)
    viewer = Viewer(ws, request.query.get("id"))
    hub.phone_viewers.add(viewer)
    await _broadcast_state(hub)
    try:
        async for msg in ws:
            if msg.type != WSMsgType.TEXT:
                continue
            try:
                data = json.loads(msg.data)
            except ValueError:
                continue
            if data.get("type") == "select":
                viewer.device_id = data.get("id")
                await _broadcast_state(hub)
                continue
            if data.get("type") in VIEWER_TO_PHONE:
                t = _target(hub, viewer)
                if t:
                    await _safe_send(t.ws, msg.data)
    finally:
        hub.phone_viewers.discard(viewer)
        await _broadcast_state(hub)
    return ws
