@echo off
chcp 936 >nul 2>&1
setlocal EnableExtensions
cd /d "%~dp0"

rem ============================================================
rem  XDR Agent 安装脚本
rem
rem  提权判定为什么不用 net session：
rem     net session 依赖 Server(LanmanServer) 服务。不少精简版/加固过的
rem     Windows 10 默认把该服务停用，此时即便已经是管理员，net session
rem     依然返回失败 —— 旧脚本据此判定"没有权限"，再弹一次 UAC，还是失败，
rem     再弹…… 用户看到的就是一层层窗口不停闪。
rem     这里改用令牌角色判定（不依赖任何服务），并加 "--elevated" 哨兵：
rem     提权后仍不是管理员就直接报错退出，绝不自我重启。
rem ============================================================

set "IS_ADMIN="
for /f "delims=" %%i in ('powershell -NoProfile -ExecutionPolicy Bypass -Command "([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)" 2^>nul') do set "IS_ADMIN=%%i"

if /i "%IS_ADMIN%"=="True" goto :run

if /i "%~1"=="--elevated" (
    echo.
    echo [!] 已请求管理员权限，但当前窗口仍不是管理员。
    echo     请关闭本窗口，右键 install-service.bat 选择"以管理员身份运行"。
    echo.
    pause
    exit /b 1
)

echo.
echo [*] 需要管理员权限，正在弹出提权确认...
echo     若没有看到 UAC 窗口，请右键本文件选择"以管理员身份运行"。
powershell -NoProfile -ExecutionPolicy Bypass -Command "try { Start-Process -FilePath '%~f0' -ArgumentList '--elevated' -Verb RunAs -ErrorAction Stop } catch { exit 1 }"
if errorlevel 1 (
    echo.
    echo [!] 提权被取消或失败。请右键 install-service.bat 选择"以管理员身份运行"。
    echo.
    pause
)
exit /b

:run
echo.
echo ============================================
echo   XDR Agent - 安装为开机自启服务
echo ============================================
echo.

powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0service.ps1" -Action install
set "RC=%errorlevel%"

echo.
if not "%RC%"=="0" (
    echo [!] 安装过程返回错误码 %RC%，请把上面的输出发给管理员。
) else (
    echo [*] 安装脚本执行完毕。
)
echo.
pause
exit /b %RC%
