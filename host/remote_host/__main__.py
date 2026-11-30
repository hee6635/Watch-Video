import argparse
import asyncio
import logging
import os
import sys
import threading
import urllib.error
import urllib.request
import webbrowser

from . import input_control
from .auth import AuthManager
from .config import Config, config_dir
from .server import Hub, serve


def setup_logging(verbose):
    handlers = [logging.FileHandler(config_dir() / "host.log", encoding="utf-8")]
    if sys.stderr:
        handlers.append(logging.StreamHandler())
    logging.basicConfig(level=logging.DEBUG if verbose else logging.INFO,
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
                        handlers=handlers)


def alert(msg):
    logging.error(msg)
    if sys.platform == "win32":
        import ctypes
        ctypes.windll.user32.MessageBoxW(None, msg, "Watch-Video", 0x30)


def existing_instance(port):
    """이미 이 포트에서 Watch-Video 가 돌고 있으면 True, 다른 프로그램이면 False, 비어 있으면 None"""
    try:
        with urllib.request.urlopen(f"http://127.0.0.1:{port}/", timeout=2) as r:
            return b"Watch-Video" in r.read(4096)
    except OSError as e:
        if isinstance(e, urllib.error.HTTPError):
            return False
        return None


def main(argv=None):
    p = argparse.ArgumentParser(prog="remote_host", description="Watch-Video PC 호스트")
    p.add_argument("--port", type=int, help="포트 (기본 8765)")
    p.add_argument("--no-tray", action="store_true", help="트레이 아이콘 없이 실행")
    p.add_argument("--pair", action="store_true", help="시작하자마자 페어링 코드 표시")
    p.add_argument("--fake", action="store_true", help="테스트용 가짜 화면/입력")
    p.add_argument("-v", "--verbose", action="store_true")
    args = p.parse_args(argv)

    if args.fake:
        os.environ["WATCHVIDEO_FAKE"] = "1"
    setup_logging(args.verbose)
    input_control.set_dpi_aware()

    config = Config()
    if args.port:
        config.data["port"] = args.port
    auth = AuthManager(config)
    input_ctl = input_control.FakeInput() if args.fake else input_control.make_input()
    hub = Hub(config, auth, input_ctl, int(config.data["port"]))

    # 중복 실행 방지: 이미 켜져 있으면 그 프로그램의 관리 페이지만 열고 끝냄
    running = existing_instance(hub.port)
    if running:
        logging.info("이미 실행 중이에요. 관리 페이지를 엽니다.")
        webbrowser.open(hub.admin_url())
        return
    if running is False:
        alert(f"포트 {hub.port}를 다른 프로그램이 쓰고 있어서 시작할 수 없어요.")
        return

    from .power import PowerKeeper
    hub.power = PowerKeeper(hub)   # 절전 방지 (켜져 있는 동안 원격 접속 대기)

    if args.pair or not config.data["devices"]:
        code = auth.start_pairing()
        logging.info("페어링 코드: %s (5분간 유효)", code)

    stop = threading.Event()
    started = threading.Event()
    loop_holder = {}

    def run_server():
        async def _main():
            ev = asyncio.Event()
            loop_holder["loop"] = asyncio.get_running_loop()
            loop_holder["event"] = ev
            await serve(hub, stop_event=ev, on_started=started.set)
        try:
            asyncio.run(_main())
        except Exception:
            logging.exception("서버 오류")
        finally:
            stop.set()

    def shutdown():
        loop = loop_holder.get("loop")
        if loop:
            loop.call_soon_threadsafe(loop_holder["event"].set)

    t = threading.Thread(target=run_server, name="server", daemon=True)
    t.start()
    while not started.wait(0.2):
        if stop.is_set():
            alert(f"서버를 시작하지 못했어요 (포트 {hub.port}). 로그: {config_dir() / 'host.log'}")
            return

    if args.no_tray:
        try:
            while not stop.wait(0.5):
                pass
        except KeyboardInterrupt:
            shutdown()
    else:
        from .tray import Tray
        tray = Tray(hub, on_quit=shutdown)
        if not config.data["devices"]:
            # 처음 실행이면 관리 페이지를 열어 코드 안내
            threading.Timer(1.5, tray._open_admin).start()
        tray.run()
    t.join(timeout=3)


if __name__ == "__main__":
    main()
