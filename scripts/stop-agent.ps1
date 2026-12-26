<#
.SYNOPSIS
    停止 XDR 探针进程。

.DESCRIPTION
    原实现是 `Get-WmiObject Win32_Process | Where-Object { $_.Name -match "python" }`，
    它只看进程名，会杀掉这台机器上**所有** python 进程——包括开发者自己跑的
    Jupyter、 pytest、别的项目脚本。这是实打实的数据损失风险，不是风格问题。

    改成按 **CommandLine** 匹配探针的特征路径（xdr-agent/main.py）。
    同时必须注意：探针是两个进程（python.exe 启动后有一个子进程），
    只按名字匹配会漏，只按 PID 硬编码又会过期，所以按命令行特征找全集再一起停。

.PARAMETER WhatIf
    只列出将被停止的进程，不真的停。默认行为受 $ConfirmPreference 影响。
#>
[CmdletBinding(SupportsShouldProcess = $true)]
param()

$ErrorActionPreference = 'Stop'

# 探针的进程特征：命令行里同时含 main.py 与 xdr-agent
# 用 -like 而不是 -match，避免路径里的正则元字符（如 . 和 \）被误解释
$Needle1 = '*main.py*'
$Needle2 = '*xdr-agent*'

function Get-AgentProcesses {
    Get-CimInstance Win32_Process -Filter "Name='python.exe'" -ErrorAction SilentlyContinue |
        Where-Object {
            $_.CommandLine -and
            $_.CommandLine -like $Needle1 -and
            $_.CommandLine -like $Needle2
        }
}

$targets = @(Get-AgentProcesses)

if ($targets.Count -eq 0) {
    Write-Output '未发现运行中的 XDR 探针进程。'
    exit 0
}

Write-Output "发现 $($targets.Count) 个 XDR 探针进程："
foreach ($p in $targets) {
    Write-Output "  PID=$($p.ProcessId)  父PID=$($p.ParentProcessId)"
}

$stopped = 0
foreach ($p in $targets) {
    $desc = "XDR 探针 PID=$($p.ProcessId)"
    if ($PSCmdlet.ShouldProcess($desc, '停止')) {
        try {
            Stop-Process -Id $p.ProcessId -Force -ErrorAction Stop
            $stopped++
        } catch {
            # 进程可能在枚举与停止之间自己退出了，这不是错误
            Write-Warning "停止 PID=$($p.ProcessId) 失败: $($_.Exception.Message)"
        }
    }
}

# 复核：不能只看 Stop-Process 没抛异常就宣布成功
Start-Sleep -Seconds 2
$left = @(Get-AgentProcesses)
if ($left.Count -eq 0) {
    Write-Output "已停止 $stopped 个进程，确认无残留。"
    exit 0
} else {
    Write-Warning "仍有 $($left.Count) 个探针进程存活: $(($left.ProcessId) -join ', ')"
    exit 1
}
