@echo off
setlocal EnableExtensions DisableDelayedExpansion
for /f "tokens=2 delims=:" %%P in ('chcp') do set "oldPage=%%P"
chcp 65001 >nul
set "result=1"
if not "%~1"=="" (
    echo 正式站端不接受命令行参数，请在 station.properties 配置本站。
    goto finish
)
rem 已安装的独立实例由后台管理进程持有，重复打开只核验状态。
set "stationDir=%LOCALAPPDATA%\Firestation\production"
if exist "%stationDir%\instance.json" goto managed
if not exist "%~dp0backend\production\station.properties" (
    echo 尚未安装正式站。请先按 backend\docs\production.md 生成配置并初始化独立生产库。
    goto finish
)
if not exist "%~dp0backend\target\firestation-0.1.0.jar" (
    echo 找不到正式站端程序，请先完成 backend 构建。
    goto finish
)
set "runtime=java.exe"
if defined JAVA_HOME set "runtime=%JAVA_HOME%\bin\java.exe"
pushd "%~dp0backend\production" || goto finish
rem 仅使用正式站配置，关闭进程不会释放站库。
"%runtime%" -jar "..\target\firestation-0.1.0.jar" --spring.profiles.active=production --spring.config.location=classpath:/ --spring.config.import=file:./station.properties
set "result=%errorlevel%"
popd
goto finish
:managed
python.exe -I -B -X utf8 "%stationDir%\windows_station.py" start
set "result=%errorlevel%"
:finish
if not "%result%"=="0" pause
if defined oldPage chcp %oldPage% >nul
exit /b %result%
