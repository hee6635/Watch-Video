"""화면 캡처 + JPEG 인코딩.

한 Capturer 는 한 스레드에서만 사용해야 합니다 (mss 제약).
"""
import io
import logging
import math
import os
import time

from PIL import Image, ImageDraw

log = logging.getLogger(__name__)

# 화질 프리셋: (최대 가로 픽셀, JPEG 품질). 0 = 원본 크기
QUALITY = {
    "low": (1280, 45),
    "medium": (1600, 65),
    "high": (1920, 80),
    "max": (0, 88),
}


class MssCapturer:
    def __init__(self):
        import mss
        self.sct = mss.mss()

    def monitors(self):
        return [
            {"left": m["left"], "top": m["top"], "width": m["width"], "height": m["height"]}
            for m in self.sct.monitors[1:]
        ]

    def grab(self, rect):
        shot = self.sct.grab(rect)
        return shot.size, bytes(shot.raw)


class FakeCapturer:
    """테스트용: 시계가 움직이는 가짜 모니터 2개."""

    def monitors(self):
        return [
            {"left": 0, "top": 0, "width": 1920, "height": 1080},
            {"left": 1920, "top": 0, "width": 1280, "height": 1024},
        ]

    def grab(self, rect):
        w, h = rect["width"], rect["height"]
        img = Image.new("RGB", (w, h), (30, 60, 110) if rect["left"] == 0 else (90, 40, 70))
        d = ImageDraw.Draw(img)
        for x in range(0, w, 160):
            d.line([(x, 0), (x, h)], fill=(60, 90, 140))
        for y in range(0, h, 160):
            d.line([(0, y), (w, y)], fill=(60, 90, 140))
        d.text((40, 40), time.strftime("FAKE SCREEN %H:%M:%S"), fill="white")
        raw = img.tobytes("raw", "BGRX")
        return (w, h), raw


def make_capturer():
    if os.environ.get("WATCHVIDEO_FAKE") == "1":
        return FakeCapturer()
    return MssCapturer()


def diff_box(a, b, w, h, strips=16):
    """두 BGRX 화면에서 바뀐 영역 (x0, y0, x1, y1) 을 찾음. 같으면 None."""
    if a == b:
        return None
    stride = w * 4
    top = 0
    while top < h and a[top * stride:(top + 1) * stride] == b[top * stride:(top + 1) * stride]:
        top += 1
    if top == h:
        return None
    bottom = h - 1
    while bottom > top and a[bottom * stride:(bottom + 1) * stride] == b[bottom * stride:(bottom + 1) * stride]:
        bottom -= 1
    sw = -(-w // strips)

    def strip_changed(i):
        x0, x1 = i * sw * 4, min(w, (i + 1) * sw) * 4
        for y in range(top, bottom + 1):
            o = y * stride
            if a[o + x0:o + x1] != b[o + x0:o + x1]:
                return True
        return False

    left = 0
    while left < strips - 1 and not strip_changed(left):
        left += 1
    right = strips - 1
    while right > left and not strip_changed(right):
        right -= 1
    return left * sw, top, min(w, (right + 1) * sw), bottom + 1


def encode_frame(size, raw, quality_key, box=None):
    """JPEG 인코딩. box 가 있으면 그 부분만 (변경 영역 전송).

    반환: (jpeg, 출력 전체 가로, 세로, (dx, dy, dw, dh) 출력 좌표에서 이 조각의 위치)
    """
    max_w, q = QUALITY.get(quality_key, QUALITY["medium"])
    w, h = size
    img = Image.frombuffer("RGB", size, raw, "raw", "BGRX", 0, 1)
    s = max_w / w if max_w and w > max_w else 1.0
    ow, oh = round(w * s), round(h * s)
    region = None
    if box is not None:
        x0, y0, x1, y1 = box
        dx0, dy0 = max(0, int(x0 * s) - 1), max(0, int(y0 * s) - 1)
        dx1, dy1 = min(ow, math.ceil(x1 * s) + 1), min(oh, math.ceil(y1 * s) + 1)
        dw, dh = dx1 - dx0, dy1 - dy0
        if dw * dh < ow * oh * 0.5:
            if s == 1.0:
                region = img.crop((dx0, dy0, dx1, dy1))
            else:
                src = (dx0 / s, dy0 / s, min(w, dx1 / s), min(h, dy1 / s))
                region = img.resize((dw, dh), Image.BILINEAR, box=src)
            pos = (dx0, dy0, dw, dh)
    if region is None:
        region = img if s == 1.0 else img.resize((ow, oh), Image.BILINEAR)
        pos = (0, 0, ow, oh)
    buf = io.BytesIO()
    region.save(buf, "JPEG", quality=q)
    return buf.getvalue(), ow, oh, pos
