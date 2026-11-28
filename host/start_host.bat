@echo off
chcp 65001 >nul
REM 설치 없이 바로 실행 (처음 한 번은 필요한 패키지를 설치합니다)
cd /d %~dp0
python -m pip install -q -r requirements.txt
start "" pythonw run_host.pyw
