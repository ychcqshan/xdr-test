# XDR 后端微服务停止脚本
# 端口清单来自 service-map.ps1，与启动脚本共用一份定义。
$ErrorActionPreference = 'Continue'

. (Join-Path $PSScriptRoot 'service-map.ps1')

Write-Host '--- 停止 XDR 后端服务 ---' -ForegroundColor Cyan

# 1. 按端口精确关闭
foreach ($port in $XdrAllPorts) {
    $connections = Get-NetTCPConnection -LocalPort $port -State Listen -ErrorAction SilentlyContinue
    if (!$connections) { continue }

    foreach ($conn in $connections) {
        $procId = $conn.OwningProcess
        if ($procId -gt 4) {
            Write-Host "    [$port] 监听进程 PID=$procId，正在停止..." -ForegroundColor Yellow
            Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
        }
    }
}

# 2. 兜底：清理命令行里带本项目 xdr-server 的残留 java 进程
Write-Host '[*] 清理残留 XDR Java 进程...' -ForegroundColor Cyan
$residual = Get-CimInstance Win32_Process |
    Where-Object { $_.Name -eq 'java.exe' -and $_.CommandLine -like "*$XdrServerPath*" }

foreach ($proc in $residual) {
    Write-Host "    PID=$($proc.ProcessId) 已强制结束" -ForegroundColor Red
    Stop-Process -Id $proc.ProcessId -Force -ErrorAction SilentlyContinue
}

Write-Host '=========================================='
Write-Host 'XDR 后端服务已全部停止' -ForegroundColor Green
