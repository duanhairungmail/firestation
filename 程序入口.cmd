@echo off
setlocal EnableExtensions DisableDelayedExpansion
pushd "%~dp0frontend" || exit /b 1
for /f "tokens=2 delims=:" %%P in ('chcp') do set "oldPage=%%P"
chcp 65001 >nul
set "result=1"
if not "%~1"=="" (
    echo 正式入口不接受启动参数。开发测试请使用「告警控制联调.cmd」。
    set "result=2"
    goto finish
)
if not exist "node_modules\electron\dist\electron.exe" (
    echo 找不到监测客户端，请在 frontend 目录执行 npm.cmd ci。
    pause
    goto finish
)
rem 只加载正式站，端口和站点类型由客户端核验。禁止传入联调参数。
"node_modules\electron\dist\electron.exe" .
set "result=%errorlevel%"
:finish
if defined oldPage chcp %oldPage% >nul
popd
exit /b %result%
