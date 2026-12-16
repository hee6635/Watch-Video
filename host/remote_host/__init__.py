import os

# Windows 에서 aiohttp 의 sendfile(파일 직접 전송)이 백신/VM 네트워크 드라이버와 충돌하면
# 브라우저에 ERR_INVALID_RESPONSE 가 날 수 있어서 끔 (파일이 작아서 속도 차이 없음).
# aiohttp 를 import 하기 전에 설정해야 적용됨.
os.environ.setdefault("AIOHTTP_NOSENDFILE", "1")
