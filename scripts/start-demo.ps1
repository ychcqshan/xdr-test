# XDR 本地演示一键启动
# 用途：演示/汇报前用一个脚本把「后端 9 个服务 + 前端开发服务器」拉起来，并做健康检查。
# 说明：后端由 start-backend.ps1 以 Start-Process 方式拉起，本脚本退出不会连带杀掉服务；
#       前端开发服务器同理。数据库/Redis 用容器实例（3307/6379），脚本会先检查。

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
. (Join-Path $PSScriptRoot 'service-map.ps1')

$dbPort = if ($env:XDR_DB_PORT) { $env:XDR_DB_PORT } else { '3307' }
$redisPort = if ($env:XDR_REDIS_PORT) { $env:XDR_REDIS_PORT } else { '6379' }
$frontPort = if ($env:XDR_FRONT_PORT) { $env:XDR_FRONT_PORT } else { '5273' }

Write-Host '========================================' -ForegroundColor Cyan
Write-Host ' XDR 本地演示环境启动' -ForegroundColor Cyan
Write-Host '========================================' -ForegroundColor Cyan

function Test-Port([int]$Port) {
    $c = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    return [bool]$c
}

# 1. 基础设施
Write-Host "[1/4] 检查数据库与 Redis ..."
if (-not (Test-Port ([int]$dbPort))) {
    Write-Host "  [!] MySQL 未监听 $dbPort，尝试启动容器 xdr-mysql" -ForegroundColor Yellow
    docker start xdr-mysql | Out-Null
    Start-Sleep -Seconds 6
}
if (-not (Test-Port 6379)) {
    Write-Host "  [!] Redis 未监听 6379，尝试启动容器 xdr-redis" -ForegroundColor Yellow
    docker start xdr-redis | Out-Null
    Start-Sleep -Seconds 3
}
if (-not (Test-Port ([int]$dbPort))) { Write-Host "  [x] 数据库仍未就绪，请先执行：docker start xdr-mysql" -ForegroundColor Red; exit 1 }
Write-Host "  [ok] MySQL $dbPort / Redis 6379"

# 2. 后端
Write-Host "[2/4] 启动后端服务 ..."
$env:XDR_DB_PORT = $dbPort
$env:XDR_DB_HOST = 'localhost'
$env:SPRING_DATA_REDIS_HOST = 'localhost'
& (Join-Path $PSScriptRoot 'start-backend.ps1')

# 3. 前端
Write-Host "[3/4] 启动前端开发服务器 ..."
if (-not (Test-Port ([int]$frontPort))) {
    Start-Process cmd -ArgumentList '/c', "cd /d `"$root\xdr-frontend`" && npm run dev -- --port $frontPort --host 127.0.0.1" -WindowStyle Hidden
    for ($i = 0; $i -lt 30; $i++) {
        if (Test-Port ([int]$frontPort)) { break }
        Start-Sleep -Seconds 1
    }
}
if (Test-Port ([int]$frontPort)) {
    Write-Host "  [ok] 前端 http://127.0.0.1:$frontPort"
} else {
    Write-Host "  [x] 前端未起来，手动执行：cd xdr-frontend; npm run dev -- --port $frontPort" -ForegroundColor Red
}

# 4. 健康检查
Write-Host "[4/4] 健康检查 ..."
$bad = @()
foreach ($p in $XdrAllPorts) {
    if (-not (Test-Port $p)) { $bad += $p }
}
if ($bad.Count -eq 0) {
    Write-Host "  [ok] 9 个端口全部就绪" -ForegroundColor Green
} else {
    Write-Host ("  [!] 未就绪端口: " + ($bad -join ', ')) -ForegroundColor Yellow
}

try {
    $body = @{ username = 'admin'; password = 'admin123' } | ConvertTo-Json
    $r = Invoke-RestMethod -Method Post -Uri "http://127.0.0.1:$XdrGatewayPort/api/v1/auth/login" `
        -ContentType 'application/json' -Body $body -TimeoutSec 10
    if ($r.code -eq 200) { Write-Host '  [ok] 登录接口可用（admin / admin123）' -ForegroundColor Green }
} catch {
    Write-Host '  [!] 登录接口异常，请查看 logs 目录' -ForegroundColor Yellow
}

Write-Host ''
Write-Host '----------------------------------------' -ForegroundColor Cyan
Write-Host " 演示入口：http://127.0.0.1:$frontPort/login"
Write-Host ' 账号：admin / admin123'
Write-Host " 智能问答：http://127.0.0.1:$frontPort/insight"
Write-Host '----------------------------------------' -ForegroundColor Cyan
Write-Host ' 提示：演示前先在「智能问答」页发一个问题，确认数据链路正常。' -ForegroundColor DarkGray
