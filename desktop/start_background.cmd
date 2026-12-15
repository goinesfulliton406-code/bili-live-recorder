@echo off
chcp 65001 >nul
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0manage.ps1" -Action start-bg
set "EC=%errorlevel%"
if /i "%~1"=="--pause" pause
if not "%~1"=="--no-pause" (
    echo "%cmdcmdline:"='%" | findstr /i /c:"''%~f0''" >nul && pause
)
exit /b %EC%
