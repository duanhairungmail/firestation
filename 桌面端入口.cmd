@echo off
setlocal
cd /d "%~dp0backend" || exit /b 1
if not exist "..\frontend\node_modules\electron\dist\electron.exe" (
  echo Run npm ci in frontend first.
  pause
  exit /b 1
)
if exist "E:\IntelliJ IDEA 2024.3.6\jbr\bin\java.exe" set "JAVA_HOME=E:\IntelliJ IDEA 2024.3.6\jbr"
python -B -X utf8 tests\integration.py --serve --desktop
if errorlevel 1 pause
