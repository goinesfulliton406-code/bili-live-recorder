@echo off
setlocal
chcp 65001 >nul
title 口袋切片机 · v3.0.0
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
if /i "%~1"=="--tk" (
    start "" "%PYW%" "%~dp0burn_tool.py" --tk --input "%~f2"
) else (
    start "" "%PYW%" "%~dp0burn_tool.py" --gui --input "%INPUT%"
)
exit /b 0
