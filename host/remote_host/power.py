"""PC 전원 관리: 절전 방지, 화면 켜두기, 주기적으로 깨우기.

설정은 config.json 에 저장되어 폰을 닫아도 계속 적용됩니다.
Windows 의 절전 방지 요청(SetThreadExecutionState)은 스레드별이라 이 전용 스레드 하나에서만 관리합니다.
"""
import logging
import threading
import time

from . import input_control

log = logging.getLogger(__name__)

DEFAULTS = {"stay_awake": True, "display_on": False, "nudge_min": 0}
NUDGE_CHOICES = (0, 5, 10, 30, 60)


class PowerKeeper:
    def __init__(self, hub):
        self.hub = hub
        self._ev = threading.Event()
        self.last_nudge = 0.0
        threading.Thread(target=self._run, name="power", daemon=True).start()

    def settings(self):
        p = dict(DEFAULTS)
        p.update(self.hub.config.data.get("power") or {})
        return p

    def state(self):
        return {"type": "power", **self.settings(), "supported": input_control.POWER_SUPPORTED}

    def update(self, d):
        p = self.settings()
        if "stay_awake" in d:
            p["stay_awake"] = bool(d["stay_awake"])
        if "display_on" in d:
            p["display_on"] = bool(d["display_on"])
        if "nudge_min" in d:
            try:
                n = int(d["nudge_min"])
            except (TypeError, ValueError):
                n = 0
            p["nudge_min"] = n if n in NUDGE_CHOICES else 0
        with self.hub.config.lock:
            self.hub.config.data["power"] = p
            self.hub.config.save()
        log.info("전원 설정 변경: %s", p)
        self.refresh()
        return p

    def refresh(self):
        self._ev.set()

    def nudge_now(self):
        input_control.nudge()
        self.last_nudge = time.time()

    def _run(self):
        while True:
            try:
                p = self.settings()
                viewing = bool(self.hub.sessions)
                input_control.set_awake(system=p["stay_awake"] or viewing,
                                        display=p["display_on"] or viewing)
                n = p["nudge_min"]
                if n and input_control.idle_seconds() >= n * 60 and time.time() - self.last_nudge >= n * 60:
                    self.nudge_now()
            except Exception:
                log.exception("전원 관리 오류")
            self._ev.wait(20)
            self._ev.clear()
