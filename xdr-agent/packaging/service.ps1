<#
  XDR Agent 服务管理脚本（Windows 计划任务方式）

  为什么用计划任务而不是 sc create：
    xdr-agent-win.exe 是 PyInstaller 单文件控制台程序，不是 Windows 服务程序，
    用 sc create 注册后启动会返回错误 1053（服务未及时响应控制请求）。
    计划任务同样能做到「开机自启 + 失败自动重启 + 无需登录」，且不引入 nssm 等第三方依赖。

  任务配置要点：
    - 以 SYSTEM 身份运行：采集 4688/4624 安全日志、读取全盘进程与端口都需要高权限
    - BootTrigger：开机即启动，不依赖用户登录（服务器/无人值守场景可用）
    - RestartOnFailure：进程异常退出后 1 分钟自动拉起，最多 999 次
    - ExecutionTimeLimit = PT0S：不限执行时长（默认 3 天会被强杀）
    - MultipleInstancesPolicy = IgnoreNew：避免重复实例同时写 cache.db

  用法：
    powershell -ExecutionPolicy Bypass -File service.ps1 -Action install
    powershell -ExecutionPolicy Bypass -File service.ps1 -Action uninstall
    powershell -ExecutionPolicy Bypass -File service.ps1 -Action status
#>
param(
    [ValidateSet('install', 'uninstall', 'status', 'dumpxml')]
    [string]$Action = 'install',

    # 安装目录，默认 C:\Program Files\XDR-Agent
    [string]$InstallDir = '',

    [string]$TaskName = 'XDR-Agent'
)

$ErrorActionPreference = 'Stop'
$ExeName = 'xdr-agent-win.exe'

# $PSScriptRoot 是 PowerShell 3.0 才有的变量，Win7 出厂是 2.0（未装 WMF 5.1 时为空），
# 直接 $PSScriptRoot.TrimEnd() 会抛 "不能在 null 值表达式上调用方法" 并整体中断安装。
$ScriptDir = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Definition }

function Test-Admin {
    $identity = [Security.Principal.WindowsIdentity]::GetCurrent()
    $principal = New-Object Security.Principal.WindowsPrincipal($identity)
    return $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
}

function Write-Step($msg) { Write-Host "[*] $msg" -ForegroundColor Cyan }
function Write-Ok($msg)   { Write-Host "[+] $msg" -ForegroundColor Green }
function Write-Warn2($msg) { Write-Host "[!] $msg" -ForegroundColor Yellow }

function Get-TargetDir {
    if ([string]::IsNullOrWhiteSpace($InstallDir)) {
        return (Join-Path $env:ProgramFiles 'XDR-Agent')
    }
    return [IO.Path]::GetFullPath($InstallDir)
}

function New-TaskXml($dir, $exe) {
    # 任务 XML 必须是 UTF-16 编码，schtasks /XML 才能正确识别
    return @"
<?xml version="1.0" encoding="UTF-16"?>
<Task version="1.2" xmlns="http://schemas.microsoft.com/windows/2004/02/mit/task">
  <RegistrationInfo>
    <Description>XDR Endpoint Agent - auto start on boot with failure restart</Description>
    <URI>\$TaskName</URI>
  </RegistrationInfo>
  <Triggers>
    <BootTrigger>
      <Enabled>true</Enabled>
      <Delay>PT30S</Delay>
    </BootTrigger>
    <!-- 5 分钟周期触发器才是真正的"守护"：
         RestartOnFailure 只在动作返回失败码时触发，进程被 taskkill /F 强杀时任务被记为
         "已终止"（0x41306），不会重启。配合 MultipleInstancesPolicy=IgnoreNew，
         进程活着时新实例被拒，进程死了最多 5 分钟内被拉起。 -->
    <TimeTrigger>
      <Repetition>
        <Interval>PT5M</Interval>
        <StopAtDurationEnd>false</StopAtDurationEnd>
      </Repetition>
      <StartBoundary>2020-01-01T00:00:00</StartBoundary>
      <Enabled>true</Enabled>
    </TimeTrigger>
  </Triggers>
  <Principals>
    <Principal id="Author">
      <UserId>S-1-5-18</UserId>
      <RunLevel>HighestAvailable</RunLevel>
    </Principal>
  </Principals>
  <Settings>
    <MultipleInstancesPolicy>IgnoreNew</MultipleInstancesPolicy>
    <DisallowStartIfOnBatteries>false</DisallowStartIfOnBatteries>
    <StopIfGoingOnBatteries>false</StopIfGoingOnBatteries>
    <AllowHardTerminate>true</AllowHardTerminate>
    <StartWhenAvailable>true</StartWhenAvailable>
    <RunOnlyIfNetworkAvailable>false</RunOnlyIfNetworkAvailable>
    <IdleSettings>
      <StopOnIdleEnd>false</StopOnIdleEnd>
      <RestartOnIdle>false</RestartOnIdle>
    </IdleSettings>
    <AllowStartOnDemand>true</AllowStartOnDemand>
    <Enabled>true</Enabled>
    <Hidden>false</Hidden>
    <RunOnlyIfIdle>false</RunOnlyIfIdle>
    <WakeToRun>false</WakeToRun>
    <ExecutionTimeLimit>PT0S</ExecutionTimeLimit>
    <Priority>5</Priority>
    <RestartOnFailure>
      <Interval>PT1M</Interval>
      <Count>999</Count>
    </RestartOnFailure>
  </Settings>
  <Actions Context="Author">
    <Exec>
      <Command>$exe</Command>
      <WorkingDirectory>$dir</WorkingDirectory>
    </Exec>
  </Actions>
</Task>
"@
}

function Invoke-Install {
    if (-not (Test-Admin)) { throw '需要管理员权限，请右键“以管理员身份运行”' }

    $target = Get-TargetDir
    Write-Step "安装目录: $target"

    # 1. 把当前目录的文件复制到安装目录（若已在安装目录内执行则跳过）
    #    运行期数据一律不覆盖：config.yaml 里存着 agent_id，覆盖了这台终端就变成一台新资产，
    #    历史告警、基线、资产时间线全部断掉。升级场景正是"解压新版 → 跑安装脚本"。
    $src = $ScriptDir
    if ($src.TrimEnd('\') -ne $target.TrimEnd('\')) {
        Write-Step "复制文件到安装目录..."
        if (-not (Test-Path $target)) { New-Item -ItemType Directory -Path $target -Force | Out-Null }
        $keep = @('config.yaml', '.agent_token', '.secret', 'cache.db', 'logs', 'cache')
        Get-ChildItem -Path (Join-Path $src '*') -Force | ForEach-Object {
            $dest = Join-Path $target $_.Name
            if (($keep -contains $_.Name) -and (Test-Path $dest)) {
                Write-Warn2 "保留已有 $($_.Name)（运行数据不覆盖）"
                return
            }
            Copy-Item -Path $_.FullName -Destination $target -Recurse -Force
        }
        Write-Ok '文件复制完成'
    }

    $exe = Join-Path $target $ExeName
    $cfg = Join-Path $target 'config.yaml'
    if (-not (Test-Path $exe)) { throw "安装目录缺少 $ExeName" }
    if (-not (Test-Path $cfg)) { throw "安装目录缺少 config.yaml" }

    # 2. 目录授权：程序目录只读、运行数据目录可写
    #    PowerShell 2.0 对原生命令不重新加引号，路径含空格（C:\Program Files\...）会被拆成
    #    两个参数导致 icacls 报"参数无效"，所以这里走 cmd /c 加双层引号。
    #    权限原则：任何人都能改 exe = 任何普通账户下一次重启就能拿到 SYSTEM 权限。
    Write-Step '设置目录权限（程序只读，运行数据可写）...'
    $rules = @(
        "icacls ""$target"" /inheritance:r /grant *S-1-5-18:(OI)(CI)F /grant *S-1-5-32-544:(OI)(CI)F /grant *S-1-5-32-545:(OI)(CI)RX /T /C"
    )
    foreach ($rule in $rules) {
        $grant = cmd /c "$rule 2>&1"
        if ($LASTEXITCODE -ne 0) { Write-Warn2 "icacls 返回异常，登记窗口可能无法写入本地库: $grant" }
    }
    foreach ($dataDir in @('logs', 'cache')) {
        $dir = Join-Path $target $dataDir
        if (-not (Test-Path $dir)) { New-Item -ItemType Directory -Path $dir -Force | Out-Null }
        cmd /c "icacls ""$dir"" /grant *S-1-5-32-545:(OI)(CI)M /T /C 2>&1" | Out-Null
    }
    # cache.db 需要可写：由 Users 对文件本身授 M（目录保持只读，防止替换 exe）
    $cacheDb = Join-Path $target 'cache.db'
    if (Test-Path $cacheDb) {
        cmd /c "icacls ""$cacheDb"" /grant *S-1-5-32-545:M 2>&1" | Out-Null
    }

    # 3. 注册计划任务
    Write-Step "注册计划任务 [$TaskName]（SYSTEM / 开机启动 / 失败重启）..."
    $xmlPath = Join-Path $env:TEMP ('xdr-agent-task-' + [Guid]::NewGuid().ToString('N') + '.xml')
    New-TaskXml $target $exe | Out-File -FilePath $xmlPath -Encoding Unicode -Force
    try {
        $out = schtasks /Create /TN $TaskName /XML $xmlPath /F 2>&1
        if ($LASTEXITCODE -ne 0) { throw "schtasks 创建失败: $out" }
    } finally {
        Remove-Item $xmlPath -Force -ErrorAction SilentlyContinue
    }
    Write-Ok '计划任务已创建'

    # 4. 桌面快捷方式：SYSTEM 会话下 GUI 不可见，登记必须由用户自己双击触发
    Write-Step '创建“终端登记”桌面快捷方式...'
    try {
        $lnkPath = Join-Path $env:PUBLIC ('Desktop\XDR 终端登记.lnk')
        $wsh = New-Object -ComObject WScript.Shell
        $lnk = $wsh.CreateShortcut($lnkPath)
        $lnk.TargetPath = $exe
        $lnk.Arguments = '--collect-user'
        $lnk.WorkingDirectory = $target
        $lnk.Description = '登记本终端的使用人与所属单位信息'
        $lnk.IconLocation = "$exe,0"
        $lnk.Save()
        Write-Ok "已创建: $lnkPath"
    } catch {
        Write-Warn2 "快捷方式创建失败（可手动运行 $ExeName --collect-user）: $_"
    }

    # 5. 立即启动
    #    PyInstaller 单文件启动要先解压到临时目录，机械硬盘 + 杀软扫描下 6 秒根本不够，
    #    早先固定 Start-Sleep 6 会把"正常启动"误报成"进程未出现"。改成 30 秒内每 2 秒探一次。
    Write-Step '启动 Agent...'
    schtasks /Run /TN $TaskName | Out-Null
    $proc = $null
    for ($i = 1; $i -le 15; $i++) {
        Start-Sleep -Seconds 2
        $proc = Get-Process -Name 'xdr-agent-win' -ErrorAction SilentlyContinue
        if ($proc) { break }
    }
    if ($proc) {
        Write-Ok ("Agent 已运行，PID: " + (($proc | ForEach-Object { $_.Id }) -join ', '))
    } else {
        Write-Warn2 '进程未在 30 秒内出现，请查看安装目录下 logs\agent.log'
    }

    Write-Host ''
    Write-Host '安装完成。' -ForegroundColor Green
    Write-Host '  - 开机自动启动，进程异常退出后 1 分钟内自动重启' -ForegroundColor Gray
    Write-Host '  - 首次部署请双击桌面上的“XDR 终端登记”填写使用人与单位信息' -ForegroundColor Gray
    Write-Host ("  - 查看状态: powershell -File service.ps1 -Action status") -ForegroundColor Gray
}

function Invoke-Uninstall {
    if (-not (Test-Admin)) { throw '需要管理员权限，请右键“以管理员身份运行”' }

    Write-Step "停止计划任务 [$TaskName]..."
    schtasks /End /TN $TaskName 2>$null | Out-Null
    Start-Sleep -Seconds 1

    Write-Step '结束 Agent 进程...'
    $proc = Get-Process -Name 'xdr-agent-win' -ErrorAction SilentlyContinue
    if ($proc) {
        $proc | Stop-Process -Force
        Start-Sleep -Seconds 2
        Write-Ok '进程已结束'
    } else {
        Write-Ok '当前没有运行中的 Agent 进程'
    }

    Write-Step "删除计划任务 [$TaskName]..."
    $out = schtasks /Delete /TN $TaskName /F 2>&1
    if ($LASTEXITCODE -ne 0) {
        Write-Warn2 "删除任务返回: $out（若提示任务不存在可忽略）"
    } else {
        Write-Ok '计划任务已删除'
    }

    $lnkPath = Join-Path $env:PUBLIC ('Desktop\XDR 终端登记.lnk')
    if (Test-Path $lnkPath) {
        Remove-Item $lnkPath -Force -ErrorAction SilentlyContinue
        Write-Ok '桌面快捷方式已删除'
    }

    Write-Host ''
    Write-Host '卸载完成。安装目录内的文件与本地缓存未删除，如需彻底清理请手动删除该目录。' -ForegroundColor Green
}

function Invoke-Status {
    Write-Host "=== 计划任务 [$TaskName] ===" -ForegroundColor Cyan
    $exists = $true
    $query = schtasks /Query /TN $TaskName /V /FO LIST 2>&1
    if ($LASTEXITCODE -ne 0) { $exists = $false }
    if ($exists) {
        $query | Select-String -Pattern '任务名|状态|上次运行时间|上次结果|要运行的任务|作为用户运行|计划类型|TaskName|Status|Last Run Time|Last Result|Task To Run|Run As User|Schedule Type' |
            ForEach-Object { $_.Line.Trim() }
    } else {
        Write-Warn2 '计划任务未注册'
    }

    Write-Host ''
    Write-Host '=== 进程 ===' -ForegroundColor Cyan
    $proc = Get-Process -Name 'xdr-agent-win' -ErrorAction SilentlyContinue
    if ($proc) {
        $proc | Select-Object Id, @{N = 'MemoryMB'; E = { [math]::Round($_.WorkingSet64 / 1MB, 1) } }, StartTime |
            Format-Table -AutoSize | Out-String | Write-Host
    } else {
        Write-Warn2 'Agent 进程未运行'
    }
}

switch ($Action) {
    'install'   { Invoke-Install }
    'uninstall' { Invoke-Uninstall }
    'status'    { Invoke-Status }
    # 只打印将要注册的任务 XML，不写文件、不注册。用于排查环境问题或人工核对配置
    'dumpxml'   { New-TaskXml (Get-TargetDir) (Join-Path (Get-TargetDir) $ExeName) }
}
