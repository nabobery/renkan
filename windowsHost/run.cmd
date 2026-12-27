@echo off
setlocal
set "versionCheck=import sys; sys.exit(sys.version_info < (3, 9))"
if defined RENKAN_PYTHON (
  "%RENKAN_PYTHON%" -I -c "%versionCheck%" >nul 2>&1 && goto :configured
)
py -3 -I -c "%versionCheck%" >nul 2>&1 && goto :launcher
python -I -c "%versionCheck%" >nul 2>&1 && goto :path
echo Python 3.9 or later is required. Set RENKAN_PYTHON to the executable or put py or python on PATH. 1>&2
exit /b 1

:configured
set "interpreter="%RENKAN_PYTHON%""
goto :run
:launcher
set "interpreter=py -3"
goto :run
:path
set "interpreter=python"
:run
call "%~dp0build.cmd" || exit /b 1
%interpreter% -I "%~dp0suite.py"
exit /b %errorlevel%
