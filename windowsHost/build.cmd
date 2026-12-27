@echo off
setlocal
cd /d "%~dp0.." || exit /b 1
if not defined RENKAN_JDK set "RENKAN_JDK=%USERPROFILE%\.gradle\jdks\temurin-21.0.13"
set "PATH=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer;%PATH%"
call "%ProgramFiles(x86)%\Microsoft Visual Studio\2022\BuildTools\VC\Auxiliary\Build\vcvars64.bat" || exit /b 1
set "out=build\windowsHost"
if not exist "%out%\classes" mkdir "%out%\classes" || exit /b 1
set "opts=-J-Xmx192m -J-XX:ActiveProcessorCount=2 -J-XX:+UseSerialGC"
if not exist "%out%\image\bin\java.exe" (
  "%RENKAN_JDK%\bin\jlink" %opts% --add-modules java.base,jdk.management --no-header-files --no-man-pages --output "%out%\image" || exit /b 1
)
"%RENKAN_JDK%\bin\javac" %opts% -encoding UTF-8 -d "%out%\classes" windowsHost\probe\Probe.java || exit /b 1
"%RENKAN_JDK%\bin\jar" %opts% --create --file "%out%\image\probe.jar" -C "%out%\classes" Probe.class || exit /b 1
set "flags=/nologo /std:c++17 /EHsc /W4 /WX /MT /utf-8 /DUNICODE /D_UNICODE /Fo%out%\"
cl %flags% /LD /I"%RENKAN_JDK%\include" /I"%RENKAN_JDK%\include\win32" windowsHost\probe\checks.cpp /Fe%out%\image\checks.dll /link /IMPLIB:%out%\checks.lib user32.lib advapi32.lib || exit /b 1
cl %flags% /I"%RENKAN_JDK%\include" /I"%RENKAN_JDK%\include\win32" windowsHost\probe\bootstrap.cpp /Fe%out%\image\bin\bootstrap.exe /link wer.lib || exit /b 1
cl %flags% windowsHost\launcher.cpp /Fe%out%\launcher.exe /link userenv.lib advapi32.lib ole32.lib onecore.lib || exit /b 1
