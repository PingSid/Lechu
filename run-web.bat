@echo off
setlocal EnableExtensions
cd /d "%~dp0"
title File Encryption and Decryption - Local Server

rem ---------------------------------------------------------------------
rem  One-click launcher for the localhost web version.
rem  Double-click this file, or run:  run-web.bat [--port 9090]
rem ---------------------------------------------------------------------

where java >nul 2>nul
if errorlevel 1 (
    echo.
    echo  [ERROR] Java was not found on your PATH.
    echo  Install Java 8 or newer from https://adoptium.net/ and try again.
    echo.
    pause
    exit /b 1
)

where javac >nul 2>nul
if errorlevel 1 (
    echo.
    echo  [ERROR] javac was not found on your PATH.
    echo  A full JDK is required ^(a JRE alone is not enough^).
    echo.
    pause
    exit /b 1
)

rem The "Process on this PC" mode works in every browser. Chrome or Edge are
rem still preferred when available because they also support in-browser folder
rem replacement for the upload flow.
set "CHROME="
if exist "%ProgramFiles%\Google\Chrome\Application\chrome.exe" set "CHROME=%ProgramFiles%\Google\Chrome\Application\chrome.exe"
if not defined CHROME if exist "%ProgramFiles(x86)%\Google\Chrome\Application\chrome.exe" set "CHROME=%ProgramFiles(x86)%\Google\Chrome\Application\chrome.exe"
if not defined CHROME if exist "%LocalAppData%\Google\Chrome\Application\chrome.exe" set "CHROME=%LocalAppData%\Google\Chrome\Application\chrome.exe"
set "EDGE="
if exist "%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe" set "EDGE=%ProgramFiles(x86)%\Microsoft\Edge\Application\msedge.exe"
if not defined EDGE if exist "%ProgramFiles%\Microsoft\Edge\Application\msedge.exe" set "EDGE=%ProgramFiles%\Microsoft\Edge\Application\msedge.exe"

rem If this app is already running on port 8080, just open it instead of
rem starting a duplicate server.
powershell -NoProfile -ExecutionPolicy Bypass -Command ^
  "try { $r = Invoke-WebRequest 'http://127.0.0.1:8080/' -UseBasicParsing -TimeoutSec 2; if ($r.Content -match 'File Encryption') { exit 0 } else { exit 1 } } catch { exit 1 }"
if not errorlevel 1 (
    echo.
    if defined CHROME (
        echo  The app is already running. Opening it in Chrome...
        start "" "%CHROME%" "http://localhost:8080/"
    ) else if defined EDGE (
        echo  The app is already running. Opening it in Microsoft Edge...
        start "" "%EDGE%" "http://localhost:8080/"
    ) else (
        echo  The app is already running. Opening http://localhost:8080 ...
        start "" "http://localhost:8080/"
        echo.
        echo  Tip: Process on this PC works in any browser.
    )
    timeout /t 2 >nul
    exit /b 0
)

if not exist "out" mkdir "out"

echo.
echo  Compiling web server...
javac -encoding UTF-8 -d "out" "src\web\FileCipher.java" "src\web\WebServer.java"
if errorlevel 1 (
    echo.
    echo  [ERROR] Compilation failed. Scroll up for details.
    echo.
    pause
    exit /b 1
)

echo.
echo  Starting File Encryption and Decryption...
echo  Keep this window open while you use the app.
echo  Process on this PC works in any browser; Chrome/Edge also support upload folder replacement.
echo  Press Ctrl+C to stop the server.
echo.

java -cp "out" web.WebServer %*

echo.
echo  The server has stopped.
echo  If the port was busy, try:  run-web.bat --port 8081
echo.
pause
endlocal
