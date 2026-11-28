"""기기 페어링과 신뢰 기기 인증.

- 페어링은 PC에서 '새 폰 연결'을 눌렀을 때만 5분간 열립니다.
- 6자리 코드를 5번 틀리면 페어링이 즉시 닫힙니다.
- 페어링된 폰에는 무작위 토큰을 발급하고, PC에는 그 해시만 저장합니다.
  이후 그 토큰으로 접속하면 승인 없이 자동 연결됩니다.
"""
import hashlib
import hmac
import secrets
import threading
import time
import uuid

PAIRING_SECONDS = 300
MAX_ATTEMPTS = 5


def _hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


class AuthManager:
    def __init__(self, config):
        self.config = config
        self._lock = threading.Lock()
        self._code: str | None = None
        self._expires = 0.0
        self._failed = 0
        self.listeners = []  # 상태가 바뀌면 호출 (트레이 갱신 등)

    # ---- 페어링 -------------------------------------------------------
    def start_pairing(self, seconds: int = PAIRING_SECONDS) -> str:
        with self._lock:
            self._code = f"{secrets.randbelow(10**6):06d}"
            self._expires = time.time() + seconds
            self._failed = 0
            code = self._code
        self._notify()
        return code

    def stop_pairing(self):
        with self._lock:
            self._code = None
        self._notify()

    def pairing_status(self):
        """(코드, 남은 초) 또는 (None, 0)"""
        with self._lock:
            if self._code and time.time() < self._expires:
                return self._code, int(self._expires - time.time())
            self._code = None
            return None, 0

    def pair(self, code: str, name: str):
        """성공하면 (device, token), 실패하면 (None, 오류 메시지)"""
        with self._lock:
            if not self._code or time.time() >= self._expires:
                self._code = None
                return None, "PC에서 페어링 모드가 꺼져 있어요. 트레이 아이콘에서 '새 폰 연결'을 눌러주세요."
            if not hmac.compare_digest(str(code).strip(), self._code):
                self._failed += 1
                if self._failed >= MAX_ATTEMPTS:
                    self._code = None
                    msg = "코드를 너무 많이 틀려서 페어링을 닫았어요. PC에서 다시 시작해주세요."
                else:
                    msg = f"코드가 틀렸어요. ({MAX_ATTEMPTS - self._failed}번 남음)"
                return None, msg
            token = secrets.token_urlsafe(32)
            device = {
                "id": uuid.uuid4().hex[:12],
                "name": (name or "Android 폰").strip()[:40] or "Android 폰",
                "token_hash": _hash(token),
                "created": int(time.time()),
                "last_seen": int(time.time()),
            }
            self._code = None
        with self.config.lock:
            self.config.data["devices"].append(device)
            self.config.save()
        self._notify()
        return device, token

    # ---- 인증 ---------------------------------------------------------
    def verify(self, token: str):
        if not token or not isinstance(token, str):
            return None
        h = _hash(token)
        with self.config.lock:
            for dev in self.config.data["devices"]:
                if hmac.compare_digest(dev["token_hash"], h):
                    dev["last_seen"] = int(time.time())
                    self.config.save()
                    return dict(dev)
        return None

    def devices(self):
        with self.config.lock:
            return [
                {k: v for k, v in d.items() if k != "token_hash"}
                for d in self.config.data["devices"]
            ]

    def revoke(self, device_id: str) -> bool:
        with self.config.lock:
            before = len(self.config.data["devices"])
            self.config.data["devices"] = [
                d for d in self.config.data["devices"] if d["id"] != device_id
            ]
            changed = len(self.config.data["devices"]) != before
            if changed:
                self.config.save()
        if changed:
            self._notify()
        return changed

    def _notify(self):
        for fn in list(self.listeners):
            try:
                fn()
            except Exception:
                pass
