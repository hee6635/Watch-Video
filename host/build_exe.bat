@echo off
chcp 65001 >nul
REM Watch-Video 호스트를 단일 실행 파일(dist\WatchVideoHost.exe)로 빌드합니다.
cd /d %~dp0
python -m pip install -r requirements.txt pyinstaller || goto :err
python -m PyInstaller --noconfirm --onefile --noconsole --name WatchVideoHost ^
  --add-data "remote_host\web;remote_host\web" ^
  --add-data "remote_host\admin.html;remote_host" ^
  --hidden-import pystray._win32 ^
  run_host.pyw || goto :err
echo.
echo 완료: dist\WatchVideoHost.exe
pause
exit /b 0
:err
echo 빌드 실패
pause
exit /b 1
