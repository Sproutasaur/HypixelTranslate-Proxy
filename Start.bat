@echo off
setlocal
cd /d "%~dp0"
net session >nul 2>&1
if errorlevel 1 (
  echo [ERROR] Not running as administrator.
  echo Right-click this file and choose "Run as administrator".
  echo.
  pause
  exit /b 1
)
rem Port 80 may be held by IIS (W3SVC / HTTP.sys); stop it so the cape server can bind.
net stop w3svc /y >nul 2>&1
java -Xms128M -Xmx128M -jar HypixelTranslate-Proxy.jar
echo.
echo Proxy exited, code=%errorlevel%
pause
