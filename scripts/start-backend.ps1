# XDR 后端微服务启动脚本
# 端口与模块清单统一由 service-map.ps1 提供，避免与 application.yml 漂移。
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'service-map.ps1')

$stopScript = Join-Path $PSScriptRoot 'stop-backend.ps1'

Write-Host '--- XDR 后端启动 ---' -ForegroundColor Cyan
Write-Host "[*] 项目根目录: $XdrRoot"

# 基础设施地址落到环境变量，供 java 子进程继承
$env:XDR_DB_HOST = $XdrDbHost
$env:XDR_DB_PORT = $XdrDbPort
Write-Host "[*] 数据库: ${XdrDbHost}:${XdrDbPort}  Redis: ${XdrRedisHost}:${XdrRedisPort}"

function Test-TcpPort {
    param([string]$TargetHost, [int]$Port)
    $client = New-Object Net.Sockets.TcpClient
    try {
        $async = $client.BeginConnect($TargetHost, $Port, $null, $null)
        if (!$async.AsyncWaitHandle.WaitOne(1500)) { return $false }
        $client.EndConnect($async)
        return $true
    } catch { return $false } finally { $client.Close() }
}

# 快速失败：库连不上时先提示，避免启动后满屏 SQLException 掩盖真实原因
if (!(Test-TcpPort $XdrDbHost ([int]$XdrDbPort))) {
    Write-Host "[!] 无法连接数据库 ${XdrDbHost}:${XdrDbPort}" -ForegroundColor Red
    Write-Host '    本机 3306 可能被其他 MySQL 占用（口令不同），可改用容器实例：' -ForegroundColor Yellow
    Write-Host '      docker run -d --name xdr-mysql -p 3307:3306 -e MYSQL_ROOT_PASSWORD=password -v xdr-mysql-data:/var/lib/mysql mysql:8.0' -ForegroundColor DarkGray
    Write-Host '      $env:XDR_DB_PORT=3307' -ForegroundColor DarkGray
    exit 1
}

# 1. 先清理端口占用
if (Test-Path $stopScript) {
    & powershell -ExecutionPolicy Bypass -File $stopScript | Out-Host
}

# 2. 日志目录
if (!(Test-Path $XdrLogDir)) { New-Item -ItemType Directory -Path $XdrLogDir | Out-Null }

# PowerShell 5.1 的 Start-Process 遇到环境变量大小写重复键（如 HTTP_PROXY 与 http_proxy 同时存在）
# 会抛“已添加项”异常。这里清掉代理类变量，本地服务也不需要走代理。
foreach ($proxyVar in @('http_proxy', 'https_proxy', 'no_proxy', 'all_proxy')) {
    if (Test-Path "Env:$proxyVar") {
        Remove-Item "Env:$proxyVar" -ErrorAction SilentlyContinue
    }
}

function Start-XdrService {
    param($svc)

    $jarFile = Join-Path $XdrServerPath "$($svc.module)\target\$($svc.name)-1.0.0-SNAPSHOT.jar"
    $logFile = Join-Path $XdrLogDir "$($svc.name).log"
    $errFile = Join-Path $XdrLogDir "$($svc.name)-error.log"

    if (!(Test-Path $jarFile)) {
        Write-Host "[!] 缺少 JAR: $jarFile，请先执行 build-backend.ps1" -ForegroundColor Red
        return $false
    }

    Write-Host "[+] 启动 $($svc.name) (端口 $($svc.port))..." -ForegroundColor Cyan
    Start-Process java -ArgumentList "-jar `"$jarFile`"" `
        -WorkingDirectory (Join-Path $XdrServerPath $svc.module) -WindowStyle Hidden `
        -RedirectStandardOutput $logFile -RedirectStandardError $errFile

    # 健康轮询：端口监听即认为就绪
    $timeout = 60; $elapsed = 0
    Write-Host '    等待就绪' -NoNewline
    while ($elapsed -lt $timeout) {
        if (Get-NetTCPConnection -LocalPort $svc.port -State Listen -ErrorAction SilentlyContinue) {
            Write-Host ' [OK]' -ForegroundColor Green
            return $true
        }
        Write-Host '.' -NoNewline
        Start-Sleep -Seconds 2
        $elapsed += 2
    }
    Write-Host ' [超时]' -ForegroundColor Red
    return $false
}

# 3. 业务服务先启动
$failed = @()
foreach ($svc in $XdrServices) {
    if (!(Start-XdrService $svc)) { $failed += $svc.name }
}

# 4. 网关最后启动
if (!(Start-XdrService $XdrGateway)) { $failed += $XdrGateway.name }

# 5. 汇总
Write-Host ''
Write-Host '=========================================='
if ($failed.Count -eq 0) {
    Write-Host 'XDR 后端全部启动成功' -ForegroundColor Green
} else {
    Write-Host ("启动失败的模块: " + ($failed -join ', ')) -ForegroundColor Yellow
    Write-Host "请查看 $XdrLogDir 下对应日志" -ForegroundColor Yellow
}
Write-Host "网关地址: http://localhost:$XdrGatewayPort"
