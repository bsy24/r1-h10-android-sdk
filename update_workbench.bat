@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
if not exist ".git" (
  echo This folder was downloaded as a ZIP, not cloned with Git.
  echo Clone once with:
  echo   git clone -b m5-web-workbench https://github.com/bsy24/r1-h10-android-sdk.git
  pause
  exit /b 1
)
where git >nul 2>nul
if errorlevel 1 (
  echo Git is not installed or not in PATH.
  pause
  exit /b 1
)
echo Pulling latest m5-web-workbench from GitHub...
git pull --ff-only origin m5-web-workbench
if errorlevel 1 (
  echo Update failed. Please close running workbench windows or resolve local changes first.
  pause
  exit /b 1
)
call prepare_python.bat
if errorlevel 1 (
  pause
  exit /b 1
)
echo Update complete. Run start_local_manager.bat to start the workbench.
pause
