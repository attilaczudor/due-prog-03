@echo off
setlocal enabledelayedexpansion

REM ReWear WMS (due-prog-03) launcher for Windows.
REM
REM First run on a new computer:
REM   1. Finds Java 17 or newer. If there is none, downloads a portable Temurin JDK 17 into .\.runtime\jdk-17
REM      (nothing is installed system-wide).
REM   2. Looks for due-prog-03.jar next to this script. If it is missing, or older than the source code next to
REM      it, builds it first with the bundled Maven wrapper (from the project itself, or from the source\ folder
REM      of an export folder) and puts it next to this script.
REM   3. Starts the application.
REM Later runs reuse what the first run set up.

cd /d "%~dp0"
set "DIR=%~dp0"
if "%DIR:~-1%"=="\" set "DIR=%DIR:~0,-1%"
set "APP=due-prog-03"
set "RUNTIME=%DIR%\.runtime"
set "JDK_HOME="
set "JAVA_EXE="
set "SRC="

REM ---- The jar always lives next to this script; does it have to be built? ------------------------
set "JAR_PATH=%DIR%\%APP%.jar"
if exist "%DIR%\pom.xml" if exist "%DIR%\mvnw.cmd" set "SRC=%DIR%"

set "NEEDS_BUILD=0"
if not exist "%JAR_PATH%" (
    echo [ReWear WMS] No %APP%.jar next to this script: it is built first, then started.
    set "NEEDS_BUILD=1"
) else if defined SRC (
    REM Rebuild when any source file is newer than the jar.
    for /f %%r in ('powershell -NoProfile -Command "$j=(Get-Item -LiteralPath '%JAR_PATH%').LastWriteTime; if (Get-ChildItem -LiteralPath '%DIR%\src','%DIR%\pom.xml' -Recurse -File | Where-Object { $_.LastWriteTime -gt $j } | Select-Object -First 1) { 'yes' } else { 'no' }"') do (
        if "%%r"=="yes" (
            echo [ReWear WMS] The source code changed since the last build.
            set "NEEDS_BUILD=1"
        )
    )
)

REM ---- Java -----------------------------------------------------------------------------------------
echo [ReWear WMS] [1/3] Looking for Java 17 or newer...
if "%NEEDS_BUILD%"=="1" (
    call :find_jdk
    if not defined JDK_HOME call :download_jdk || goto :failed
) else (
    call :find_java
    if not defined JAVA_EXE (
        call :find_jdk
        if not defined JDK_HOME call :download_jdk || goto :failed
    )
)
if not defined JAVA_EXE set "JAVA_EXE=%JDK_HOME%\bin\javaw.exe"

REM ---- Build ----------------------------------------------------------------------------------------
if "%NEEDS_BUILD%"=="1" (
    if not defined SRC (
        REM Build from a copy, so the source\ folder of an export stays as it was handed in.
        if exist "%RUNTIME%\source" rmdir /s /q "%RUNTIME%\source"
        mkdir "%RUNTIME%\source"
        if exist "%DIR%\source\pom.xml" (
            echo [ReWear WMS] Copying the source code from source\ ...
            xcopy "%DIR%\source" "%RUNTIME%\source\%APP%-source\" /e /i /q /y >nul
        ) else if exist "%DIR%\%APP%-source.zip" (
            echo [ReWear WMS] Unpacking %APP%-source.zip ...
            pushd "%RUNTIME%\source"
            "%JDK_HOME%\bin\jar.exe" xf "%DIR%\%APP%-source.zip"
            popd
        ) else (
            echo [ReWear WMS] %APP%.jar is missing and there is no source code ^(source\ or %APP%-source.zip^) to build it from.
            goto :failed
        )
        set "SRC=%RUNTIME%\source\%APP%-source"
        if not exist "!SRC!\pom.xml" (
            echo [ReWear WMS] The source code does not hold the project ^(no pom.xml^).
            goto :failed
        )
    )
    echo [ReWear WMS] [2/3] Building %APP%.jar ^(the first build downloads Maven and the libraries; a few minutes^)...
    pushd "!SRC!"
    set "JAVA_HOME=%JDK_HOME%"
    call mvnw.cmd -q -B -DskipTests package
    set "BUILD_RESULT=!errorlevel!"
    popd
    if not "!BUILD_RESULT!"=="0" (
        echo [ReWear WMS] The build failed. See the messages above; an internet connection is needed the first time.
        goto :failed
    )
    copy /y "!SRC!\target\%APP%.jar" "%JAR_PATH%" >nul
    echo [ReWear WMS]       Built !JAR_PATH!
) else (
    echo [ReWear WMS] [2/3] Using %APP%.jar next to this script.
)

echo [ReWear WMS] [3/3] Starting ReWear WMS with %JAVA_EXE% ...
start "" "%JAVA_EXE%" -jar "%JAR_PATH%"
endlocal
exit /b 0

:failed
echo.
pause
endlocal
exit /b 1

REM ==== Helpers ========================================================================================

REM Sets MAJOR to the major version of the java.exe given as %1 (0 if it cannot be read).
:major
set "MAJOR=0"
for /f "tokens=3" %%v in ('""%~1" -version 2^>^&1 ^| findstr /i version"') do (
    set "VER=%%~v"
    for /f "delims=.-+" %%m in ("!VER!") do set "MAJOR=%%m"
    if "!MAJOR!"=="1" for /f "tokens=2 delims=." %%m in ("!VER!") do set "MAJOR=%%m"
    goto :eof
)
goto :eof

REM Checks one Java home (%1): sets JDK_HOME if it is a JDK 17+, and JAVA_EXE if it can run the app.
:check_home
if "%~1"=="" goto :eof
if not exist "%~1\bin\java.exe" goto :eof
call :major "%~1\bin\java.exe"
if !MAJOR! LSS 17 goto :eof
if not defined JAVA_EXE if exist "%~1\bin\javaw.exe" set "JAVA_EXE=%~1\bin\javaw.exe"
if not defined JDK_HOME if exist "%~1\bin\javac.exe" set "JDK_HOME=%~1"
goto :eof

REM Looks at JAVA_HOME, the portable JDK and the java on PATH.
:find_candidates
call :check_home "%JAVA_HOME%"
call :check_home "%RUNTIME%\jdk-17"
for /f "delims=" %%p in ('where java.exe 2^>nul') do (
    for %%d in ("%%~dpp..") do call :check_home "%%~fd"
)
REM The java on PATH may be a launcher stub (e.g. Oracle's javapath); ask it where its real home is.
for /f "tokens=1,* delims==" %%a in ('java -XshowSettings:properties -version 2^>^&1 ^| findstr /c:"java.home ="') do (
    set "JH=%%b"
    if "!JH:~0,1!"==" " set "JH=!JH:~1!"
    call :check_home "!JH!"
)
goto :eof

:find_java
call :find_candidates
goto :eof

:find_jdk
set "JAVA_EXE="
call :find_candidates
if defined JDK_HOME set "JAVA_EXE=%JDK_HOME%\bin\javaw.exe"
goto :eof

:download_jdk
echo [ReWear WMS] Java 17+ not found. Downloading a portable Temurin JDK 17 into .runtime\ ...
if not exist "%RUNTIME%" mkdir "%RUNTIME%"
set "ARCH=x64"
if /i "%PROCESSOR_ARCHITECTURE%"=="ARM64" set "ARCH=aarch64"
powershell -NoProfile -Command ^
    "$ErrorActionPreference = 'Stop'; $ProgressPreference = 'SilentlyContinue'; " ^
    "$zip = '%RUNTIME%\temurin17.zip'; $tmp = '%RUNTIME%\extract'; " ^
    "Invoke-WebRequest -UseBasicParsing -Uri 'https://api.adoptium.net/v3/binary/latest/17/ga/windows/%ARCH%/jdk/hotspot/normal/eclipse' -OutFile $zip; " ^
    "if (Test-Path $tmp) { Remove-Item -Recurse -Force $tmp }; " ^
    "Expand-Archive -Path $zip -DestinationPath $tmp -Force; " ^
    "$inner = Get-ChildItem -Directory $tmp | Select-Object -First 1; " ^
    "if (Test-Path '%RUNTIME%\jdk-17') { Remove-Item -Recurse -Force '%RUNTIME%\jdk-17' }; " ^
    "Move-Item $inner.FullName '%RUNTIME%\jdk-17'; " ^
    "Remove-Item -Recurse -Force $tmp; Remove-Item -Force $zip"
if not exist "%RUNTIME%\jdk-17\bin\javac.exe" (
    echo [ReWear WMS] Could not download Java 17. Check the internet connection, or install Java 17 or newer.
    exit /b 1
)
set "JDK_HOME=%RUNTIME%\jdk-17"
set "JAVA_EXE=%JDK_HOME%\bin\javaw.exe"
exit /b 0
