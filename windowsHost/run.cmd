@echo off
setlocal
call "%~dp0build.cmd" || exit /b 1
C:\Python\Python312\python.exe -I "%~dp0suite.py"
exit /b %errorlevel%
