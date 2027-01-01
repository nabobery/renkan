@echo off
setlocal
cd /d "%~dp0.." || exit /b 1
if not defined RENKAN_JDK set "RENKAN_JDK=%JAVA_HOME%"
if not defined RENKAN_JDK goto :jdk_error
if not exist "%RENKAN_JDK%\release" goto :jdk_error
if not exist "%RENKAN_JDK%\bin\javac.exe" goto :jdk_error
if not exist "%RENKAN_JDK%\bin\jlink.exe" goto :jdk_error
set "version="
for /f "usebackq tokens=1,2 delims==" %%A in ("%RENKAN_JDK%\release") do if "%%A"=="JAVA_VERSION" set "version=%%~B"
if not "%version%"=="21" if not "%version:~0,3%"=="21." goto :jdk_error
set "PATH=%ProgramFiles(x86)%\Microsoft Visual Studio\Installer;%PATH%"
set "vcvars="
for /f "delims=" %%I in ('vswhere.exe -latest -products * -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath') do set "vcvars=%%I\VC\Auxiliary\Build\vcvars64.bat"
if not defined vcvars goto :msvc_error
if not exist "%vcvars%" goto :msvc_error
call "%vcvars%" || exit /b 1
set "out=build\windowsHost"
if not exist "%out%\classes" mkdir "%out%\classes" || exit /b 1
set "opts=-J-Xmx192m -J-XX:ActiveProcessorCount=2 -J-XX:+UseSerialGC"
if not exist "%out%\image\bin\java.exe" (
  "%RENKAN_JDK%\bin\jlink" %opts% --add-modules java.base,jdk.management --no-header-files --no-man-pages --output "%out%\image" || exit /b 1
)
"%RENKAN_JDK%\bin\javac" %opts% -encoding UTF-8 -d "%out%\classes" windowsHost\probe\Probe.java || exit /b 1
"%RENKAN_JDK%\bin\jar" %opts% --create --file "%out%\image\probe.jar" -C "%out%\classes" Probe.class || exit /b 1
set "flags=/nologo /std:c++17 /EHsc /W4 /WX /MT /utf-8 /DUNICODE /D_UNICODE /Fo%out%\"
cl %flags% windowsHost\test_native.cpp /Fe%out%\test_native.exe /link advapi32.lib ntdll.lib || exit /b 1
"%out%\test_native.exe" || exit /b 1
cl %flags% /LD /I"%RENKAN_JDK%\include" /I"%RENKAN_JDK%\include\win32" windowsHost\probe\checks.cpp /Fe%out%\image\checks.dll /link /IMPLIB:%out%\checks.lib user32.lib advapi32.lib ntdll.lib || exit /b 1
cl %flags% /I"%RENKAN_JDK%\include" /I"%RENKAN_JDK%\include\win32" windowsHost\probe\bootstrap.cpp /Fe%out%\image\bin\bootstrap.exe /link wer.lib advapi32.lib ntdll.lib || exit /b 1
cl %flags% windowsHost\launcher.cpp /Fe%out%\launcher.exe /link userenv.lib advapi32.lib ole32.lib onecore.lib ntdll.lib || exit /b 1
rem Only the Windows integration test runs launcher-test.exe, which also reads RENKAN_HELPER_SCAN_STALL_MILLIS.
cl %flags% /DRENKAN_LAUNCHER_TEST_HOOKS windowsHost\launcher.cpp /Fe%out%\launcher-test.exe /link userenv.lib advapi32.lib ole32.lib onecore.lib ntdll.lib || exit /b 1
rem The helper's runtime holds no probe code. Gradle's windowsHelperJar task writes the helper's classes to %out%\helper.jar.
if not exist "%out%\helper-image\bin\java.exe" (
  "%RENKAN_JDK%\bin\jlink" %opts% --add-modules java.base,java.logging --no-header-files --no-man-pages --strip-debug --output "%out%\helper-image" || exit /b 1
)
cl %flags% /I"%RENKAN_JDK%\include" /I"%RENKAN_JDK%\include\win32" windowsHost\helper\bootstrap.cpp /Fe%out%\helper-image\bin\bootstrap.exe /link wer.lib advapi32.lib ntdll.lib || exit /b 1
exit /b 0

:jdk_error
echo Set RENKAN_JDK or JAVA_HOME to a JDK 21 directory with javac and jlink. 1>&2
exit /b 1

:msvc_error
echo Could not find MSVC x64 build tools through vswhere. 1>&2
exit /b 1
