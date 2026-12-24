@echo off
setlocal EnableExtensions DisableDelayedExpansion
pushd "%~dp0backend" || exit /b 1
for /f "tokens=2 delims=:" %%P in ('chcp') do set "oldPage=%%P"
chcp 65001 >nul
set "result=1"
set "options=--serve"
if not "%~2"=="" goto usage
if /i "%~1"=="--test" (
    set "options="
) else if /i "%~1"=="--test-ui" (
    set "options=--test-ui"
) else if /i "%~1"=="--desktop" (
    set "options=--serve --desktop"
) else if /i "%~1"=="--browser" (
    set "options=--serve --browser"
) else if /i "%~1"=="--both" (
    set "options=--serve --both"
) else if not "%~1"=="" (
    goto usage
)
rem 只启动本机隔离的模拟站。客户端使用面板发布的随机端口。
set "FIRE_HTTP_PORT="
set "PYTHONPATH=%CD%\target\py03"
if exist "E:\IntelliJ IDEA 2024.3.6\jbr\bin\java.exe" set "JAVA_HOME=E:\IntelliJ IDEA 2024.3.6\jbr"
if not exist "%JAVA_HOME%\bin\java.exe" (
    echo 找不到 Java，请将 JAVA_HOME 指向 Java 21 安装目录。
    goto failed
)
where.exe /q python.exe || (
    echo 找不到 Python，请安装 Python 3.10 或更高版本并添加到 PATH。
    goto failed
)
if "%options%"=="--serve" echo 正在启动告警控制联调模拟站…
python.exe -B -X utf8 simulator\operations.py %options%
set "result=%errorlevel%"
if "%result%"=="0" goto finish
:failed
if "%options%"=="--serve" pause
goto finish

:usage
echo 告警控制联调.cmd [--desktop ^| --browser ^| --both ^| --test ^| --test-ui]
set "result=2"
:finish
if defined oldPage chcp %oldPage% >nul
popd
exit /b %result%
