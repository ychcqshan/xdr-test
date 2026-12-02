# XDR 服务清单（端口/模块/服务名的唯一来源）
# 其他脚本通过 . "$PSScriptRoot\service-map.ps1" 引用，避免端口再次漂移。
# 端口约定：网关 8000，业务服务 8001-8007，与各服务 application.yml 的 server.port 保持一致。

$XdrRoot = Split-Path -Parent $PSScriptRoot
$XdrServerPath = Join-Path $XdrRoot 'xdr-server'
$XdrLogDir = Join-Path $XdrRoot 'logs'
$XdrGatewayPort = 8000

$XdrServices = @(
    @{ name = 'auth-service';       module = 'auth-service';       port = 8001; critical = $true },
    @{ name = 'asset-service';      module = 'asset-service';      port = 8002; critical = $true },
    @{ name = 'baseline-service';   module = 'baseline-service';   port = 8003; critical = $false },
    @{ name = 'threat-service';     module = 'threat-service';     port = 8004; critical = $true },
    @{ name = 'policy-service';     module = 'policy-service';     port = 8005; critical = $false },
    @{ name = 'upgrade-service';    module = 'upgrade-service';    port = 8006; critical = $false },
    @{ name = 'compliance-service'; module = 'compliance-service'; port = 8007; critical = $false }
)

# 网关最后启动，避免前端在业务服务未就绪时拿到 5xx
$XdrGateway = @{ name = 'api-gateway'; module = 'api-gateway'; port = $XdrGatewayPort; critical = $true }

$XdrAllPorts = @($XdrServices | ForEach-Object { $_.port }) + $XdrGatewayPort
