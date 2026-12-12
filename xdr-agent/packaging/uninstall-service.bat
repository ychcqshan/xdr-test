@echo off
chcp 936 >nul 2>&1
setlocal EnableExtensions
cd /d "%~dp0"

rem 提权判定见 install-service.bat 顶部说明：net session 依赖 Server 服务，
rem 该服务被停用时会造成"永远不是管理员"的死循环。

set "IS_ADMIN="
for /f "delims=" %%i in ('powershell -NoProfile -ExecutionPolicy Bypass -Command "([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)" 2^>nul') do set "IS_ADMIN=%%i"

if /i "%IS_ADMIN%"=="True" goto :run

if /i "%~1"=="--elevated" (
    echo.
    echo [!] 已请求管理员权限，但当前窗口仍不是管理员。
    echo     请关闭本窗口，右键 uninstall-service.bat 选择"以管理员身份运行"。
    echo.
    pause
    exit /b 1
)

echo.
echo [*] 需要管理员权限，正在弹出提权确认...
powershell -NoProfile -ExecutionPolicy Bypass -Command "try { Start-Process -FilePath '%~f0' -ArgumentList '--elevated' -Verb RunAs -ErrorAction Stop } catch { exit 1 }"
if errorlevel 1 (
    echo.
    echo [!] 提权被取消或失败。请右键 uninstall-service.bat 选择"以管理员身份运行"。
    echo.
    pause
)
exit /b

:run
echo.
echo ==============================================
echo   XDR Agent - 卸载开机自启服务
echo ==============================================
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0service.ps1" -Action uninstall
set "RC=%errorlevel%"

echo.
if not "%RC%"=="0" (
    echo [!] 卸载过程返回错误码 %RC%，请把上面的输出发给管理员。
)
echo.
pause
exit /b %RC%
