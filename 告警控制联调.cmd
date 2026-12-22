@echo off
setlocal
cd /d "%~dp0backend" || exit /b 1
if exist "E:\IntelliJ IDEA 2024.3.6\jbr\bin\java.exe" set "JAVA_HOME=E:\IntelliJ IDEA 2024.3.6\jbr"
set "PYTHONPATH=%CD%\target\py03"
if /i "%~1"=="--test" goto test
if /i "%~1"=="--test-ui" goto ui
if /i "%~1"=="--desktop" goto desktop
if /i "%~1"=="--browser" goto browser
python -B -X utf8 simulator\operations.py --serve --both
if errorlevel 1 pause
exit /b
:browser
python -B -X utf8 simulator\operations.py --serve --browser
if errorlevel 1 pause
exit /b
:desktop
python -B -X utf8 simulator\operations.py --serve --desktop
if errorlevel 1 pause
exit /b
:ui
python -B -X utf8 simulator\operations.py --test-ui
exit /b %errorlevel%
:test
python -B -X utf8 simulator\operations.py
exit /b %errorlevel%
