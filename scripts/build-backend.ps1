# XDR 后端构建脚本
$ErrorActionPreference = 'Stop'

. (Join-Path $PSScriptRoot 'service-map.ps1')

Write-Host '--- XDR 后端构建 ---' -ForegroundColor Cyan
Write-Host "[*] 项目根目录: $XdrRoot"

# 1. 环境检查
if (!(Get-Command java -ErrorAction SilentlyContinue)) { Write-Error '未找到 java，请先配置 JDK 17'; exit 1 }
if (!(Get-Command mvn -ErrorAction SilentlyContinue)) { Write-Error '未找到 mvn，请先配置 Maven'; exit 1 }

# 2. 构建前停止占用端口的服务（jar 被占用会导致构建失败）
$running = Get-NetTCPConnection -LocalPort $XdrAllPorts -State Listen -ErrorAction SilentlyContinue
if ($running) {
    Write-Host '[!] 检测到服务仍在运行，先停止...' -ForegroundColor Yellow
    & powershell -ExecutionPolicy Bypass -File (Join-Path $PSScriptRoot 'stop-backend.ps1') | Out-Host
}

# 3. 编译
Push-Location $XdrServerPath
try {
    $buildArgs = @('clean', 'install')
    if ($args -contains '-WithTests') {
        Write-Host '[*] 执行 mvn clean install（含单元测试）...' -ForegroundColor Yellow
    } else {
        $buildArgs += '-DskipTests'
        Write-Host '[*] 执行 mvn clean install -DskipTests...' -ForegroundColor Yellow
    }
    & mvn @buildArgs
    if ($LASTEXITCODE -ne 0) { throw "Maven 构建失败，退出码 $LASTEXITCODE" }
} finally {
    Pop-Location
}

Write-Host '=========================================='
Write-Host 'XDR 后端构建完成' -ForegroundColor Green
