"""작업 표시줄 트레이 아이콘. 접속 중이면 초록, 페어링 중이면 주황으로 바뀝니다."""
import threading
import time
import webbrowser

import pystray
from PIL import Image, ImageDraw

from . import autostart

COLORS = {"idle": (120, 130, 145), "pairing": (240, 150, 30), "connected": (40, 170, 80)}


def _icon_image(state):
    img = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    c = COLORS[state]
    d.rounded_rectangle((4, 8, 60, 46), radius=6, fill=c)
    d.rectangle((10, 14, 54, 40), fill=(255, 255, 255, 230))
    d.rectangle((26, 46, 38, 52), fill=c)
    d.rounded_rectangle((16, 52, 48, 58), radius=3, fill=c)
    return img


class Tray:
    def __init__(self, hub, on_quit):
        self.hub = hub
        self.on_quit = on_quit
        self._last_state = None
        self.icon = pystray.Icon("WatchVideo", _icon_image("idle"), "Watch-Video", self._menu())
        hub.listeners.append(self.refresh)
        hub.auth.listeners.append(self.refresh)

    def _status_text(self, _item=None):
        names = self.hub.connected_names()
        phones = [p.device["name"] for p in list(self.hub.phones.values())]
        if names or phones:
            parts = []
            if names:
                parts.append("PC 조작 중: " + ", ".join(names))
            if phones:
                parts.append("폰 공유 대기: " + ", ".join(phones))
            return " / ".join(parts)
        code, _ = self.hub.auth.pairing_status()
        if code:
            return f"페어링 코드: {code}"
        return "대기 중 (접속 없음)"

    def _menu(self):
        M = pystray.MenuItem
        items = [
            M(self._status_text, None, enabled=False),
            pystray.Menu.SEPARATOR,
            M("새 폰 연결 (페어링 코드)", self._pair),
            M("관리 페이지 열기", self._open_admin, default=True),
            M("내 폰 화면 보기", lambda *_: webbrowser.open(self.hub.phone_url())),
        ]
        if autostart.supported():
            items.append(M("Windows 시작 시 자동 실행", self._toggle_autostart,
                           checked=lambda _i: autostart.is_enabled()))
        items += [pystray.Menu.SEPARATOR, M("종료", self._quit)]
        return pystray.Menu(*items)

    def _pair(self, *_):
        code = self.hub.auth.start_pairing()
        try:
            self.icon.notify(f"폰에서 코드 {code} 를 입력하세요 (5분간 유효)", "Watch-Video 페어링")
        except Exception:
            pass
        self._open_admin()

    def _open_admin(self, *_):
        webbrowser.open(self.hub.admin_url())

    def _toggle_autostart(self, *_):
        autostart.set_enabled(not autostart.is_enabled())

    def _quit(self, *_):
        self.icon.stop()
        self.on_quit()

    def refresh(self):
        if self.hub.sessions:
            state = "connected"
        elif self.hub.auth.pairing_status()[0]:
            state = "pairing"
        else:
            state = "idle"
        try:
            if state != self._last_state:
                self._last_state = state
                self.icon.icon = _icon_image(state)
            self.icon.title = "Watch-Video — " + self._status_text()
            self.icon.update_menu()
        except Exception:
            pass

    def run(self):
        def setup(icon):
            icon.visible = True
            self.refresh()
            # 페어링 코드 만료 등 시간에 따른 변화 반영
            def tick():
                while icon.visible:
                    time.sleep(5)
                    self.refresh()
            threading.Thread(target=tick, daemon=True).start()
        self.icon.run(setup=setup)
