@echo off
setlocal
chcp 65001 >nul
title 口袋切片机 · v2.0.1
set "INPUT=%~f1"
cd /d "%~dp0"
set "PY=python"
set "PYW=pythonw"
if exist "%~dp0.venv\Scripts\pythonw.exe" (
    set "PY=%~dp0.venv\Scripts\python.exe"
    set "PYW=%~dp0.venv\Scripts\pythonw.exe"
)
if exist "%~dp0runtime\python\pythonw.exe" (
    set "PY=%~dp0runtime\python\python.exe"
    set "PYW=%~dp0runtime\python\pythonw.exe"
)
"%PY%" -c "import tkinter" >nul 2>nul
if errorlevel 1 goto :no_tk
start "" "%PYW%" "%~dp0burn_tool.py" --gui --input "%INPUT%"
exit /b 0

:no_tk
echo 当前环境缺少 tkinter。可使用命令行模式：
echo   python burn_tool.py --session "session.json" --batch-burn
echo   python burn_tool.py --xml "弹幕.xml" --highlights
echo   python burn_tool.py --xml "弹幕.xml" --ass-only
echo   python burn_tool.py --xml "弹幕.xml" --video "录播.mp4"
pause
exit /b 1
