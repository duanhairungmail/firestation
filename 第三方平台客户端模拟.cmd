@echo off
setlocal
cd /d "%~dp0backend" || exit /b 1
python -B -X utf8 tools\partner_client.py %*
set "CLIENT_EXIT=%errorlevel%"
echo.
if "%CLIENT_EXIT%"=="0" (
    echo Partner client finished. Exit code 0.
) else (
    echo Partner client failed. Exit code %CLIENT_EXIT%.
)
echo Press any key to close this window.
pause >nul
exit /b %CLIENT_EXIT%
