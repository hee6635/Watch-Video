"""화면 캡처 + JPEG 인코딩.

한 Capturer 는 한 스레드에서만 사용해야 합니다 (mss 제약).
"""
import io
import logging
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

_ARROW = [(0, 0), (0, 17), (4, 13), (7, 20), (10, 19), (7, 12), (12, 12)]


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


def encode_frame(size, raw, quality_key, cursor_in_image=None):
    max_w, q = QUALITY.get(quality_key, QUALITY["medium"])
    img = Image.frombuffer("RGB", size, raw, "raw", "BGRX", 0, 1)
    w, h = size
    if max_w and w > max_w:
        img = img.resize((max_w, round(h * max_w / w)), Image.BILINEAR)
    if cursor_in_image:
        cx, cy = cursor_in_image
        cx *= img.width
        cy *= img.height
        if 0 <= cx < img.width and 0 <= cy < img.height:
            pts = [(cx + x, cy + y) for x, y in _ARROW]
            ImageDraw.Draw(img).polygon(pts, fill="white", outline="black")
    buf = io.BytesIO()
    img.save(buf, "JPEG", quality=q)
    return buf.getvalue(), img.width, img.height
