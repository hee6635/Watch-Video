import argparse
import asyncio
import logging
import os
import sys
import threading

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

    if args.pair or not config.data["devices"]:
        code = auth.start_pairing()
        logging.info("페어링 코드: %s (5분간 유효)", code)

    stop = threading.Event()
    loop_holder = {}

    def run_server():
        async def _main():
            ev = asyncio.Event()
            loop_holder["loop"] = asyncio.get_running_loop()
            loop_holder["event"] = ev
            await serve(hub, stop_event=ev)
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
