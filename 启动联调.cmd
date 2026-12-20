@echo off
setlocal
cd /d "%~dp0backend"
if exist "E:\IntelliJ IDEA 2024.3.6\jbr\bin\java.exe" set "JAVA_HOME=E:\IntelliJ IDEA 2024.3.6\jbr"
if not exist "target\firestation-0.1.0.jar" (
  echo Build the station JAR first. See README.md.
  pause
  exit /b 1
)
if /i "%~1"=="--test" goto test
python -B -X utf8 tests\integration.py --serve --open
if errorlevel 1 pause
exit /b
:test
python -B -X utf8 tests\integration.py
exit /b %errorlevel%
