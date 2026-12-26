<#
.SYNOPSIS
    启动 XDR 探针（Windows 计划任务专用入口）。

.DESCRIPTION
    为什么单独写这个脚本，不复用 scripts/start-*.ps1：
      那些脚本面向"后端 9 个 Java 服务 + 前端"，且用 Start-Process 启动后
      **无法把环境变量传给子进程**（这是已知缺陷）。探针必需的
      XDR_ENROLL_SECRET 正是靠环境变量注入的——config.yaml 里没有这个字段，
      而 get_base_path() 把配置路径钉死在 xdr-agent/ 下，改别处无效。
      所以这里用 $env: + 直接调用可执行文件，让变量在子进程里天然可见。

    为什么不用 bash 脚本：
      bash 只存在于 WorkBuddy 自带的 PortableGit 里，随客户端升级路径就会变。
      计划任务是长期驻留的系统配置，不能绑在一个会消失的解释器上。

.PARAMETER Foreground
    前台运行，便于手工排查。不加此参数时行为不变（同样阻塞，由计划任务托管）。
#>
[CmdletBinding()]
param(
    [switch]$Foreground
)

$ErrorActionPreference = 'Stop'

# 项目根：本脚本在 <root>/scripts/ 下
$Root = Split-Path -Parent $PSScriptRoot
if (-not (Test-Path (Join-Path $Root 'xdr-agent\main.py'))) {
    Write-Error "找不到 xdr-agent\main.py，$Root 似乎不是项目根目录"
    exit 1
}

$Python = Join-Path $Root '.venv-agent\Scripts\python.exe'
if (-not (Test-Path $Python)) {
    Write-Error "找不到虚拟环境解释器: $Python（请先对 xdr-agent/requirements.txt 执行 pip install）"
    exit 1
}

# 探针注册凭证：从文件读，不写进脚本、不写进命令行（命令行参数对其他进程可见）
$SecretFile = Join-Path $Root 'artifacts\creds\enroll_secret.txt'
if (Test-Path $SecretFile) {
    $env:XDR_ENROLL_SECRET = (Get-Content $SecretFile -Raw).Trim()
} else {
    # 不直接退出：没有凭证时服务端会按 fail-closed 拒绝注册，
    # 日志里能看到 401，比在这里静默失败好排查。
    Write-Warning "未找到 $SecretFile，探针将无法通过注册校验"
}

# 清掉代理：本机 curl/requests 若继承 HTTP_PROXY，会连不上 localhost 的服务
foreach ($v in 'http_proxy', 'https_proxy', 'HTTP_PROXY', 'HTTPS_PROXY', 'ALL_PROXY', 'all_proxy') {
    Remove-Item "env:$v" -ErrorAction SilentlyContinue
}

$LogDir = Join-Path $Root 'xdr-agent\logs'
if (-not (Test-Path $LogDir)) { New-Item -ItemType Directory -Path $LogDir -Force | Out-Null }

# 切到项目根：main.py 用相对路径 xdr-agent/... 定位配置与缓存
Set-Location $Root

# 用 & 直接调用并让输出流到 stdout：
# 计划任务会把 stdout 收走，同时 main.py 自己也写 logs/stdout.log。
# 不要用 *> 或 | Out-File —— 管道读满会关掉写入端，长驻进程收到 SIGPIPE 般的中断
# （之前 `| head -50` 就是这样把探针杀掉的，表面还显示 exit 0）。
& $Python 'xdr-agent/main.py'
exit $LASTEXITCODE
