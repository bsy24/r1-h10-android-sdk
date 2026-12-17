@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
call prepare_python.bat
if errorlevel 1 goto failed
"%PY%" -X utf8 local_ble_server.py --host 127.0.0.1 --port 8766 --open
if not errorlevel 1 exit /b 0
:failed
pause
exit /b 1
