"""마우스/키보드 입력 주입.

Windows에서는 SendInput 을 사용하고, 다른 OS(개발/테스트용)에서는 입력을
로그로만 남기는 가짜 구현을 사용합니다.
"""
import logging
import sys

log = logging.getLogger(__name__)

VK = {
    "backspace": 0x08, "tab": 0x09, "enter": 0x0D, "shift": 0x10, "ctrl": 0x11,
    "alt": 0x12, "pause": 0x13, "capslock": 0x14, "hangul": 0x15, "hanja": 0x19,
    "esc": 0x1B, "space": 0x20, "pageup": 0x21, "pagedown": 0x22, "end": 0x23,
    "home": 0x24, "left": 0x25, "up": 0x26, "right": 0x27, "down": 0x28,
    "printscreen": 0x2C, "insert": 0x2D, "delete": 0x2E, "win": 0x5B,
    "menu": 0x5D, "volumemute": 0xAD, "volumedown": 0xAE, "volumeup": 0xAF,
    "medianext": 0xB0, "mediaprev": 0xB1, "mediaplay": 0xB3,
}
VK.update({f"f{i}": 0x6F + i for i in range(1, 13)})
VK.update({chr(c): c - 32 for c in range(ord("a"), ord("z") + 1)})
VK.update({str(d): 0x30 + d for d in range(10)})
# 기호 키 (미국식 배열 기준 자리): Ctrl+/ 같은 단축키용
VK.update({";": 0xBA, "=": 0xBB, ",": 0xBC, "-": 0xBD, ".": 0xBE, "/": 0xBF, "`": 0xC0,
           "[": 0xDB, "\\": 0xDC, "]": 0xDD, "'": 0xDE})

EXTENDED = {"insert", "delete", "home", "end", "pageup", "pagedown", "left", "up",
            "right", "down", "win", "menu", "printscreen"}


def vk_for(name: str):
    if not isinstance(name, str):
        return None
    return VK.get(name.lower())


class FakeInput:
    """Windows가 아닐 때 사용하는 테스트용 구현."""

    def __init__(self):
        self.pos = (100, 100)
        self.events = []

    def _log(self, *ev):
        self.events.append(ev)
        del self.events[:-200]
        log.debug("input %s", ev)

    def get_cursor_pos(self):
        return self.pos

    def move_abs(self, x, y):
        self.pos = (int(x), int(y))
        self._log("move", *self.pos)

    def button(self, btn, down):
        self._log("button", btn, down)

    def click(self, btn, count=1):
        self._log("click", btn, count)

    def scroll(self, dy=0.0, dx=0.0):
        self._log("scroll", dy, dx)

    def key(self, name, down=None):
        self._log("key", name, down)

    def combo(self, keys):
        self._log("combo", tuple(keys))

    def text(self, s):
        self._log("text", s)


if sys.platform == "win32":
    import ctypes
    from ctypes import wintypes

    user32 = ctypes.WinDLL("user32", use_last_error=True)
    ULONG_PTR = ctypes.c_size_t

    class MOUSEINPUT(ctypes.Structure):
        _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG),
                    ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
                    ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR)]

    class KEYBDINPUT(ctypes.Structure):
        _fields_ = [("wVk", wintypes.WORD), ("wScan", wintypes.WORD),
                    ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD),
                    ("dwExtraInfo", ULONG_PTR)]

    class HARDWAREINPUT(ctypes.Structure):
        _fields_ = [("uMsg", wintypes.DWORD), ("wParamL", wintypes.WORD),
                    ("wParamH", wintypes.WORD)]

    class _INPUTUNION(ctypes.Union):
        _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

    class INPUT(ctypes.Structure):
        _anonymous_ = ("u",)
        _fields_ = [("type", wintypes.DWORD), ("u", _INPUTUNION)]

    user32.SendInput.argtypes = (wintypes.UINT, ctypes.POINTER(INPUT), ctypes.c_int)
    user32.SendInput.restype = wintypes.UINT

    INPUT_MOUSE, INPUT_KEYBOARD = 0, 1
    MOVE, ABSOLUTE, VIRTUALDESK = 0x0001, 0x8000, 0x4000
    WHEEL, HWHEEL = 0x0800, 0x1000
    BTN_FLAGS = {"left": (0x0002, 0x0004), "right": (0x0008, 0x0010),
                 "middle": (0x0020, 0x0040)}
    KEYEVENTF_EXTENDEDKEY, KEYEVENTF_KEYUP, KEYEVENTF_UNICODE = 0x1, 0x2, 0x4
    SM_XVIRTUALSCREEN, SM_YVIRTUALSCREEN = 76, 77
    SM_CXVIRTUALSCREEN, SM_CYVIRTUALSCREEN = 78, 79

    def _send(*inputs):
        arr = (INPUT * len(inputs))(*inputs)
        n = user32.SendInput(len(inputs), arr, ctypes.sizeof(INPUT))
        if n != len(inputs):
            log.debug("SendInput 일부 실패 (관리자 권한 창일 수 있음): %s", ctypes.get_last_error())

    def _mouse(flags, dx=0, dy=0, data=0):
        return INPUT(type=INPUT_MOUSE, mi=MOUSEINPUT(dx, dy, data & 0xFFFFFFFF, flags, 0, 0))

    def _kbd(vk=0, scan=0, flags=0):
        return INPUT(type=INPUT_KEYBOARD, ki=KEYBDINPUT(vk, scan, flags, 0, 0))

    class WinInput:
        def get_cursor_pos(self):
            pt = wintypes.POINT()
            user32.GetCursorPos(ctypes.byref(pt))
            return pt.x, pt.y

        def move_abs(self, x, y):
            vx = user32.GetSystemMetrics(SM_XVIRTUALSCREEN)
            vy = user32.GetSystemMetrics(SM_YVIRTUALSCREEN)
            vw = max(1, user32.GetSystemMetrics(SM_CXVIRTUALSCREEN) - 1)
            vh = max(1, user32.GetSystemMetrics(SM_CYVIRTUALSCREEN) - 1)
            nx = round((x - vx) * 65535 / vw)
            ny = round((y - vy) * 65535 / vh)
            _send(_mouse(MOVE | ABSOLUTE | VIRTUALDESK, nx, ny))

        def button(self, btn, down):
            flags = BTN_FLAGS.get(btn)
            if flags:
                _send(_mouse(flags[0] if down else flags[1]))

        def click(self, btn, count=1):
            flags = BTN_FLAGS.get(btn)
            if not flags:
                return
            seq = []
            for _ in range(max(1, min(3, int(count)))):
                seq += [_mouse(flags[0]), _mouse(flags[1])]
            _send(*seq)

        def scroll(self, dy=0.0, dx=0.0):
            if dy:
                _send(_mouse(WHEEL, data=int(round(dy * 120))))
            if dx:
                _send(_mouse(HWHEEL, data=int(round(dx * 120))))

        def _key_input(self, name, down):
            vk = vk_for(name)
            if vk is None:
                return None
            flags = 0 if down else KEYEVENTF_KEYUP
            if name.lower() in EXTENDED:
                flags |= KEYEVENTF_EXTENDEDKEY
            return _kbd(vk=vk, flags=flags)

        def key(self, name, down=None):
            if down is None:
                a, b = self._key_input(name, True), self._key_input(name, False)
                if a:
                    _send(a, b)
            else:
                k = self._key_input(name, bool(down))
                if k:
                    _send(k)

        def combo(self, keys):
            downs = [self._key_input(k, True) for k in keys]
            ups = [self._key_input(k, False) for k in reversed(keys)]
            seq = [k for k in downs + ups if k]
            if seq:
                _send(*seq)

        def text(self, s):
            seq = []
            for ch in s:
                if ch == "\n":
                    seq += [self._key_input("enter", True), self._key_input("enter", False)]
                    continue
                data = ch.encode("utf-16-le")
                for i in range(0, len(data), 2):
                    unit = int.from_bytes(data[i:i + 2], "little")
                    seq.append(_kbd(scan=unit, flags=KEYEVENTF_UNICODE))
                    seq.append(_kbd(scan=unit, flags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP))
            if seq:
                _send(*seq)

    def make_input():
        return WinInput()

    def set_dpi_aware():
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(2)
        except Exception:
            try:
                user32.SetProcessDPIAware()
            except Exception:
                pass

    ES_CONTINUOUS, ES_SYSTEM_REQUIRED, ES_DISPLAY_REQUIRED = 0x80000000, 0x00000001, 0x00000002

    POWER_SUPPORTED = True
    kernel32 = ctypes.WinDLL("kernel32")
    kernel32.GetTickCount.restype = wintypes.DWORD

    class LASTINPUTINFO(ctypes.Structure):
        _fields_ = [("cbSize", wintypes.UINT), ("dwTime", wintypes.DWORD)]

    def set_awake(system=True, display=False):
        """이 스레드가 요청하는 동안 PC가 절전/최대 절전(system), 화면 끄기(display)로 들어가지 않게 함"""
        flags = ES_CONTINUOUS | (ES_SYSTEM_REQUIRED if system else 0) | (ES_DISPLAY_REQUIRED if display else 0)
        kernel32.SetThreadExecutionState(flags)

    def idle_seconds():
        li = LASTINPUTINFO()
        li.cbSize = ctypes.sizeof(li)
        if not user32.GetLastInputInfo(ctypes.byref(li)):
            return 0.0
        return ((kernel32.GetTickCount() - li.dwTime) & 0xFFFFFFFF) / 1000.0

    def nudge():
        """눈에 안 보이게 마우스를 1px 움직였다 되돌림 → 사용 중으로 인식 (잠금·화면보호기·절전 방지)"""
        _send(_mouse(MOVE, 1, 0), _mouse(MOVE, -1, 0))
else:
    def make_input():
        return FakeInput()

    def set_dpi_aware():
        pass

    POWER_SUPPORTED = False

    def set_awake(system=True, display=False):
        pass

    def idle_seconds():
        return 0.0

    def nudge():
        log.debug("nudge")
