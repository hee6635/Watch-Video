"""설정과 신뢰 기기 목록을 %APPDATA%\\WatchVideo\\config.json 에 저장합니다."""
import json
import os
import threading
from pathlib import Path

APP_NAME = "WatchVideo"

DEFAULTS = {
    "port": 8765,
    "devices": [],
}


def config_dir() -> Path:
    override = os.environ.get("WATCHVIDEO_CONFIG_DIR")
    if override:
        p = Path(override)
    else:
        base = os.environ.get("APPDATA") or str(Path.home() / ".config")
        p = Path(base) / APP_NAME
    p.mkdir(parents=True, exist_ok=True)
    return p


class Config:
    def __init__(self, path: Path | None = None):
        self.path = path or (config_dir() / "config.json")
        self._lock = threading.RLock()
        self.data = json.loads(json.dumps(DEFAULTS))
        if self.path.exists():
            try:
                self.data.update(json.loads(self.path.read_text("utf-8")))
            except (OSError, ValueError):
                pass

    @property
    def lock(self):
        return self._lock

    def save(self):
        with self._lock:
            tmp = self.path.with_suffix(".tmp")
            tmp.write_text(json.dumps(self.data, ensure_ascii=False, indent=2), "utf-8")
            os.replace(tmp, self.path)
