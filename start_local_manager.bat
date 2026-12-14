@echo off
chcp 65001 >nul
setlocal
set "SCRIPT_DIR=%~dp0"
set "VENV_PY=%SCRIPT_DIR%..\.pio-venv\Scripts\python.exe"

if exist "%VENV_PY%" (
  set "PY=%VENV_PY%"
) else (
  set "PY=python"
)

echo 正在启动 Capsule 本地一键全扫管理台 (http://127.0.0.1:8765)...
"%PY%" "%SCRIPT_DIR%local_ble_server.py" --host 127.0.0.1 --port 8765 --open
pause
