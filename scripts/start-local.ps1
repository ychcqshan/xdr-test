# XDR 后端本地测试快捷启动
# 本机 3306 常被 Windows 服务 MySQL80 占用且 root 口令不同，这里默认指向容器实例
if (-not $env:XDR_DB_PORT) { $env:XDR_DB_PORT = '3307' }
if (-not $env:XDR_REDIS_PORT) { $env:XDR_REDIS_PORT = '6379' }

Write-Host "[*] 本地模式: MySQL 端口 $env:XDR_DB_PORT / Redis 端口 $env:XDR_REDIS_PORT"

& (Join-Path $PSScriptRoot 'start-backend.ps1')
