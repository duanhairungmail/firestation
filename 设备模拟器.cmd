@echo off
setlocal
cd /d "%~dp0backend" || exit /b 1
set "PYTHONPATH=%CD%\target\py03"
python -B -X utf8 simulator\panel.py %*
if errorlevel 1 pause
