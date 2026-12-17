@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
call prepare_python.bat
if errorlevel 1 goto failed
set "UPDATE=--update-on-start"
if /i "%~1"=="--updated" set "UPDATE="
rem Parse this block before Git can replace this file. Code 10 reloads the new launcher once.
(
  "%PY%" -X utf8 local_ble_server.py --host 127.0.0.1 --port 8766 --open %UPDATE%
  if not errorlevel 1 exit /b 0
  if errorlevel 10 if not errorlevel 11 "%~f0" --updated
)
:failed
pause
exit /b 1
