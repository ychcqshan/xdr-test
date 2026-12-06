@echo off
setlocal
cd /d "%~dp0"

rem Check administrator privileges
net session >nul 2>&1
if %errorLevel% neq 0 (
    echo.
    echo [*] Administrator privileges required. Requesting elevation...
    powershell -NoProfile -Command "Start-Process -FilePath '%~f0' -Verb RunAs"
    exit /b
)

echo.
echo ============================================
echo   XDR Agent - Install as auto-start service
echo ============================================
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0service.ps1" -Action install

echo.
pause
