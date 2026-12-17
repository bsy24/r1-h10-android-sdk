@echo off
set "PY=%~dp0.venv\Scripts\python.exe"
if exist "%PY%" goto check
if exist "%~dp0..\.tools\pio\Scripts\python.exe" (
  set "PY=%~dp0..\.tools\pio\Scripts\python.exe"
  exit /b 0
)
where py >nul 2>nul
if not errorlevel 1 (
  py -3 -m venv .venv >nul 2>nul
)
if not exist "%PY%" (
  python -m venv .venv
)
if errorlevel 1 goto fail
:check
"%PY%" -c "import sys; assert sys.version_info >= (3,11)" >nul 2>nul
if errorlevel 1 goto fail
"%PY%" -c "import bleak, cryptography, requests, win32crypt" >nul 2>nul
if not errorlevel 1 exit /b 0
"%PY%" -m pip install -r requirements.txt
exit /b %errorlevel%
:fail
echo Please install Python 3.11 or newer for Windows with the Python Launcher.
exit /b 1
