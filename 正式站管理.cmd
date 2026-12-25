@echo off
setlocal EnableExtensions DisableDelayedExpansion
set "result="
for /f "tokens=2 delims=:" %%P in ('chcp') do set "oldPage=%%P"
chcp 65001 >nul
set "manager=%LOCALAPPDATA%\Firestation\production\windows_station.py"
if not exist "%LOCALAPPDATA%\Firestation\production\instance.json" (
    echo 尚未安装当前用户的常驻站，请参阅 backend\docs\production.md
    goto finish
)
echo 正式站管理    1 状态    2 启动    3 重启    4 停止    0 退出
echo 口令管理      5 本机查看 admin 口令    6 修改 admin 口令    7 配置本站 MQTT 口令
choice /c 12345670 /n /m "请选择 "
if errorlevel 8 goto end
if errorlevel 7 goto mqtt
if errorlevel 6 goto admin
if errorlevel 5 goto password
if errorlevel 4 goto stop
if errorlevel 3 goto restart
if errorlevel 2 goto start
python.exe -I -B -X utf8 "%manager%" status
goto finish
:start
python.exe -I -B -X utf8 "%manager%" start
goto finish
:restart
python.exe -I -B -X utf8 "%manager%" restart
goto finish
:stop
python.exe -I -B -X utf8 "%manager%" stop
goto finish
:admin
python.exe -B -X utf8 "%~dp0backend\tools\station_password.py" admin
goto finish
:mqtt
python.exe -B -X utf8 "%~dp0backend\tools\station_password.py" mqtt
goto finish
:password
python.exe -I -B -X utf8 "%manager%" admin
pause
cls
goto end
:finish
set "result=%errorlevel%"
pause
:end
if defined oldPage chcp %oldPage% >nul
if defined result exit /b %result%
