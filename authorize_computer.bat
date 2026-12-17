@echo off
setlocal
chcp 65001 >nul
cd /d "%~dp0"
call prepare_python.bat
if errorlevel 1 goto finished
"%PY%" -X utf8 -c "print('1. \u65b0\u7535\u8111\u751f\u6210\u7533\u8bf7 (request)\n2. \u7ba1\u7406\u5458\u6279\u51c6\u7533\u8bf7 (grant)\n3. \u65b0\u7535\u8111\u63a5\u6536\u6388\u6743 (accept)')"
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
