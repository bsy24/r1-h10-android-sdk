@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
call prepare_python.bat
if errorlevel 1 goto finished
echo 1. 新电脑生成申请
echo 2. 管理员批准申请
echo 3. 新电脑接收授权
choice /c 123 /n
if errorlevel 3 (
  set ACTION=accept
) else if errorlevel 2 (
  set ACTION=grant
) else (
  set ACTION=request
)
"%PY%" -X utf8 device_access.py %ACTION%
:finished
pause
