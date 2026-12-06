@echo off
setlocal
cd /d "%~dp0"
title XDR 终端登记

rem 以普通用户身份运行即可，不需要管理员权限。
rem Agent 主进程以 SYSTEM 身份在后台运行（会话 0），界面弹不出来，
rem 所以首次部署后需要用户自己双击本文件完成一次登记。
if exist "%~dp0xdr-agent-win.exe" (
    "%~dp0xdr-agent-win.exe" --collect-user
) else (
    echo [x] xdr-agent-win.exe not found in this folder.
)

rem 提前结束（已上报成功）也停一下，让用户看到结果
echo.
echo 登记窗口已关闭。若提交时提示上报失败，请检查网络后重新运行本文件。
pause
