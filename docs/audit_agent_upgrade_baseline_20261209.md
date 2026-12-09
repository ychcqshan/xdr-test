# 探针交付、远程升级、基线审计 —— 技术审计报告

日期：2026-12-09　审计对象：v2.3.0 探针分发包 / upgrade-service / baseline-service
方法：源码逐行核对 + 分发包解包核对 + 线上接口实测（`111.229.201.185`）

---

## 一、结论摘要

| 问题 | 结论 | 等级 |
|---|---|---|
| 探针服务注册 | **有 1 个会导致资产身份丢失的 P0 缺陷**，另有 6 处可靠性/安全缺陷 | 🔴 |
| Win7 可用性 | **当前 exe 无法在 Win7 运行**（内嵌 Python 3.12），且即使换 Python 也有 3 项功能降级 | 🔴 |
| 远程升级 | **完全不可用**。服务端链路完整，Agent 端 0 行代码，网关不放行，线上 0 包 0 任务 | 🔴 |
| 基线审计 | **代码成体系但从未启用**（线上基线总数 = 0），另有 2 个技术缺陷使其"启用后也不准" | 🟡 |

一句话：**这个系统的"管理面"已经建好了，"执行面"大面积是空壳。** 页面上能点、数据库里有表、接口能返回 200，但终端侧没有对应动作。这种形态在验收演示时最容易翻车——因为它看起来全都对。

---

## 二、探针打包与服务注册

### 2.1 P0：重装会清空 agent_id，等于换一台新资产

**证据链**

1. `xdr-agent/build_release.py:44` 打包时把 `agent_id` 强制置空：
   ```python
   text = re.sub(r'^(\s*agent_id:\s*).*$', r'\1""', text, flags=re.M)
   ```
2. `xdr-agent/packaging/service.ps1:112-116` 安装时无条件覆盖目标目录：
   ```powershell
   Copy-Item -Path (Join-Path $src '*') -Destination $target -Recurse -Force
   ```
   没有排除 `config.yaml`、`cache.db`、`.secret`、`logs`。
3. `xdr-agent/main.py:389` 启动判定：
   ```python
   need_register = cfg['agent'].get('re_register', False) or not get_agent_id()
   ```
4. 一旦 `need_register` 为真，`main.py:395-405` 会 **生成新 `AGENT-xxxx` 并清空 cache.db 的 user_info / event_cache**。

**后果**：终端上跑着 2.3.0，出 2.4.0 后按标准流程"解压→跑 install-service.bat"，`config.yaml` 被新版空模板覆盖 → 老 agent_id 丢失 → 生成新 ID → **服务端多一台资产，旧资产变离线**。历史告警、基线偏差、资产时间线全部断在旧 ID 上。500 台终端升级一次，资产表翻倍、告警关联全断。

这是整套交付里唯一一个"按正常操作就会出事"的缺陷。

**修法**（二选一，建议 A）

A. 安装脚本只补缺失文件，绝不覆盖运行数据：
```powershell
$keep = @('config.yaml', '.agent_token', 'cache.db', '.secret', 'logs', 'cache')
Get-ChildItem -Path (Join-Path $src '*') | ForEach-Object {
    if ($keep -contains $_.Name -and (Test-Path (Join-Path $target $_.Name))) { return }
    Copy-Item $_.FullName -Destination $target -Recurse -Force
}
```
B. 打包时把 `config.yaml` 改名 `config.yaml.template`，安装时仅当目标不存在才复制。

---

### 2.2 P1：`RestartOnFailure` 不覆盖"被 kill"场景

`service.ps1:90-93`：
```xml
<RestartOnFailure><Interval>PT1M</Interval><Count>999</Count></RestartOnFailure>
```

Windows 任务计划程序的 `RestartOnFailure` 只在**动作本身返回失败**时触发。进程被 `taskkill /F` 强杀时，任务被记录为 "Task terminated"（`0x41306`），**不会重启**。

所以之前留给用户的验收动作——"`taskkill /F /IM xdr-agent-win.exe` 看 1 分钟内是否自动拉起"——**大概率失败**，但这不代表服务不正常，是语义不匹配。

**修法**：加一个 5 分钟周期触发器 + `IgnoreNew`，用"定时试图启动、已在跑就拒绝"实现真正的进程守护：
```xml
<TimeTrigger>
  <Repetition><Interval>PT5M</Interval><StopAtDurationEnd>false</StopAtDurationEnd></Repetition>
  <StartBoundary>2020-01-01T00:00:00</StartBoundary>
  <Enabled>true</Enabled>
</TimeTrigger>
```
配合已有的 `MultipleInstancesPolicy=IgnoreNew`，进程活着时新实例被拒，进程死了 5 分钟内必被拉起。这是零依赖、最可靠的做法。

---

### 2.3 P1：安装目录授权过宽 = 本地提权到 SYSTEM

`service.ps1:128`：
```powershell
icacls $target /grant '*S-1-5-32-545:(OI)(CI)M' /T /C
```
给 **Users 组整个安装目录的 Modify**（含 exe、config、cache.db）。

程序以 **SYSTEM** 身份运行 → 任何本地普通用户替换 `xdr-agent-win.exe` 或改 `config.yaml`，下次开机/重启即获 SYSTEM 权限。这是标准的本地提权路径（等价 CVSS 7.8），攻击者不需要任何漏洞，只需要一个普通账户。

**修法**：程序文件只读、数据目录可写，分层授权：
```powershell
icacls $target /inheritance:r /grant 'SYSTEM:(OI)(CI)F' /grant 'Administrators:(OI)(CI)F' /grant 'Users:(OI)(CI)RX'
foreach ($d in 'logs','cache') { New-Item -ItemType Directory -Path (Join-Path $target $d) -Force | Out-Null
  icacls (Join-Path $target $d) /grant 'Users:(OI)(CI)M' /T /C }
```
`cache.db` 与 `.secret` 放到 `%ProgramData%\XDR-Agent\`（Users 只给该子目录 M），程序目录保持 RX。这同时也解决 2.4 的 SYSTEM 写临时文件问题。

---

### 2.4 P2：三处 Windows 兼容性/健壮性缺陷

| # | 位置 | 问题 | 触发条件 | 修法 |
|---|---|---|---|---|
| 1 | `service.ps1:112` `$src = $PSScriptRoot` | `$PSScriptRoot` 是 **PS 3.0+** 变量，PowerShell 2.0 下为 `$null`，`$src.TrimEnd()` 抛 "cannot call a method on null-valued expression"，`ErrorActionPreference='Stop'` 直接终止 | Win7 未装 WMF 5.1（企业默认状态） | `$src = if ($PSScriptRoot) { $PSScriptRoot } else { Split-Path -Parent $MyInvocation.MyCommand.Definition }` |
| 2 | `service.ps1:128` `icacls $target ...` | PS 2.0 对原生命令**不重新加引号**，`C:\Program Files\XDR-Agent` 被拆成两个参数 → icacls 报"参数无效" | 同上 | `cmd /c "icacls ""$target"" /grant *S-1-5-32-545:(OI)(CI)M /T /C"` |
| 3 | `service.ps1:163` | 启动后只 `Start-Sleep 6` 就查进程，PyInstaller onefile 解压 + 老机器磁盘慢，6 秒不够 → 误报"进程未出现" | 机械硬盘 / 杀软扫描 / 首次运行 | 改为轮询 30 秒，每 2 秒查一次 |

### 2.5 P2：SYSTEM 会话仍会尝试弹不可见窗口

`main.py:442` 在启动时无条件 `user_mgr.check_and_collect()` → `manager.py:65` 在无本地记录时 `_launch_gui_async()` 起线程 `tk.Tk()` + `mainloop()`。

session 0 能创建窗口但用户永远看不到，线程会**永久阻塞在一个不可见窗口的 mainloop 上**。虽然 `daemon=True` 不阻塞采集，但每台首次部署的终端都多一个僵尸 GUI 线程，且与常驻进程争 `cache.db`。

`--collect-user` 的设计绕过了这个问题（用户自己双击桌面快捷方式），但常驻进程里那条弹窗路径没关掉。

**修法**：弹窗前判断会话是否可交互：
```python
def _is_interactive_session() -> bool:
    if sys.platform != 'win32': return True
    import ctypes
    return ctypes.windll.user32.GetProcessWindowStation() != 0 and \
           ctypes.windll.kernel32.WTSGetActiveConsoleSessionId() == \
           ctypes.c_ulong(ctypes.windll.kernel32.ProcessIdToSessionId(os.getpid())).value
```
不可交互时只记日志，等 `--collect-user` 补。

### 2.6 P2：无代码签名

`xdr-agent-win.spec:84` `codesign_identity=None`。22MB 未签名 exe + onefile 自解压行为，**Windows Defender SmartScreen 与多数企业 EDR 会直接拦截或隔离**。实测环境中"装不上"的一半原因会落在这一条上。

**建议**：申请企业代码签名证书（OV/EV），在 CI 里 `signtool sign /fd sha256 /tr ... /td sha256`。EV 证书还能免 SmartScreen 信誉积累期。

---

## 三、Win7 可用性

### 3.1 硬结论：当前 exe 在 Win7 上跑不起来

实测分发包内嵌运行时为 **`python312.dll`**（从 `xdr-agent/dist/xdr-agent-win.exe` 二进制中提取）：

```
python312.dll
ucrtbase.dll
api-ms-win-crt-{conio,convert,environment,filesystem,heap,locale}-l1-1-0.dll
```

CPython 官方支持线：**Python 3.9 是最后一个支持 Windows 7 的版本**，3.10 起最低要求 Windows 8.1，3.12 官方文档写明 "Windows 8.1 and newer"。3.12 的 `python312.dll` 依赖 `PathCch*` 系列 API（`api-ms-win-core-path-l1-1-0.dll`），该组 API 在 Win7 上不存在。

预期失败形态：双击无反应，或事件日志出现
`无法定位程序输入点 PathCchCanonicalizeEx 于动态链接库 KERNEL32.dll` / `api-ms-win-core-path-l1-1-0.dll 缺失`。

即使补装 KB2999226（UCRT），也不解决 `PathCch` 缺失——那是 OS 组件级别的问题，不是运行库能补的。

**结论：要支持 Win7，必须单独出一份 Python 3.8 或 3.9 打包的产物。**

```
# 单独 venv，Python 3.8.10（官方最后支持 Win7 的 3.8 系列）
py -3.8 -m venv .venv-win7
.venv-win7\Scripts\pip install -r requirements.txt
.venv-win7\Scripts\pyinstaller xdr-agent-win.spec --distpath dist-win7
```
注意依赖也要锁旧版本（`cryptography`、`psutil`、`pyinstaller` 新版本同样放弃 Win7）。建议做两条产线：`xdr-agent-win10.zip` / `xdr-agent-win7.zip`，服务端按客户端 OS 版本下发对应包。

### 3.2 就算跑起来，Win7 上还有 3 项功能降级

| 能力 | Win7 表现 | 原因 |
|---|---|---|
| 命令监控（4688） | **只能拿到进程名，拿不到命令行** → 命令规则匹配全部失效 | 4688 的 `CommandLine` 字段与"审核进程创建→包含命令行"策略是 **Win10 / Server 2016** 才有的能力。`command_monitor.py:157` 读 `data.get('CommandLine')` 在 Win7 恒为空 |
| PowerShell 4104 脚本块日志 | 默认无事件 | 需 PowerShell 5.0+ 与 ScriptBlockLogging 组策略；Win7 出厂是 2.0 |
| 流量监听 | 需装 Npcap 旧版（0.99x）；新版 Npcap 已要求 Win10+ | `traffic_collector.start_sniffing()` 依赖 raw socket / Npcap |

`service.ps1` 的注释里承诺"以 SYSTEM 身份运行：采集 4688/4624 安全日志"，在 Win7 上这个承诺只能兑现一半（4624 登录日志 Win7 有，4688 只有壳）。

### 3.3 另外两个前置条件（Win7/Win10 通用）

1. **UCRT**：`ucrtbase.dll` 需要 KB2999226（Win7 SP1 / Win8 未打补丁时缺失）。
2. **TLS**：若后续启用 HTTPS，Win7 需 KB3140245 + 注册表启用 TLS 1.2，否则 `requests` 握手失败。

### 3.4 战略建议

Win7 已于 2020-01 停止支持（ESU 也已到期）。**建议不做全功能 Win7 适配，改为"最小可用版"**：只保留资产采集 + 心跳 + 告警上报，砍掉 4104、流量监听、命令监控（这三项在 Win7 上本来就没数据）。这样 3.9 打包 + 剔除 scapy 后体积能压到 15MB 以内，兼容性和可维护性都更好。

---

## 四、远程升级

### 4.1 现状：链路在 Agent 侧完全断裂

服务端是完整的：

```
UpgradeController
  POST /upgrades/packages/upload        上传 + 落盘 + SHA-256
  GET  /upgrades/packages/{id}/verify   重算校验
  POST /upgrades/packages/{id}/rollout  按 agentIds + percent 建任务
  GET  /upgrades/tasks/pending/{agentId}  Agent 拉待办
  POST /upgrades/tasks/status           Agent 回传状态
```

但三个断点让它一步都走不动：

**断点 1：Agent 没有升级执行器。**
`grep -rn "UPGRADE" xdr-agent/agent/` 结果为空。`main.py:220-231` 的指令分发只认三种：
```python
if cmd_type in ("TERMINATE_PROCESS", "TERMINATE"): ...
elif cmd_type == "DELETE_FILE": ...
elif cmd_type == "INTRUSION_SCAN": ...
else: error_msg = f"不支持的指令类型: {cmd_type}"
```

**断点 2：Agent 从不拉升级任务。**
`comm_manager.py:305-307` 只轮询 `/api/v1/policies/commands/pending/{agentId}`，没有任何对 `/upgrades/tasks/pending/` 的调用。

**断点 3：网关不放行 AGENT 令牌访问升级接口。**
`JwtAuthFilter.java:144-165` 的 `isAgentOnlyPath` 白名单里没有 `/api/v1/upgrades/**`。即便 Agent 去拉，`agentToken != agentOnlyPath` 直接 `forbidden`（403）+ `agentIdMatchesPath` 也没登记这条路径。

**线上实测印证**：升级包 **0 条**、升级任务 **0 条** —— 功能从未被使用过。

**前端文案是虚假承诺**：`UpgradeView.vue:249` 的提示原文"输入目标 Agent ID，多个用英文逗号分隔。**任务创建后由 Agent 拉取执行**"。实际 Agent 永远不会拉。点了"灰度下发"只是往 `upgrade_task` 表插一行 `PENDING`，状态永远不动。

### 4.2 能不能做？能，补 4 件事即可闭环

| # | 改动 | 位置 | 工作量 |
|---|---|---|---|
| 1 | **让 Agent 拉任务**（最优：塞进心跳响应，不新增轮询） | `heartbeat` 返回体加 `pendingUpgrade`；`main.py` 心跳回调里处理 | 0.5d |
| 2 | **Agent 升级执行器**：下载 → 校验 SHA-256 → 原子替换 → 重启自身 | 新增 `agent/upgrade/updater.py` | 1.5d |
| 3 | **网关放行** 3 条路径给 AGENT 令牌 | `JwtAuthFilter.isAgentOnlyPath` + `agentIdMatchesPath` | 0.5d |
| 4 | **回滚保护**：保留 `xdr-agent-win.exe.bak`，新版本启动失败 3 次自动回滚 | `updater.py` + 计划任务计数 | 1d |

替换自身的技术要点（Windows 上正在运行的 exe 不能覆盖自己）：

```
1. 下载到 %ProgramData%\XDR-Agent\update\xdr-agent-win.exe.new
2. 校验 SHA-256 == 服务端下发的 checksum，不符直接丢弃
3. 写一个 update.bat 到临时目录：
   :wait
   taskkill /F /IM xdr-agent-win.exe 2>nul
   timeout /t 2 >nul
   copy /y "...\xdr-agent-win.exe.new" "C:\Program Files\XDR-Agent\xdr-agent-win.exe"
   schtasks /Run /TN XDR-Agent
4. Agent 用 subprocess.Popen(update.bat, creationflags=DETACHED_PROCESS) 拉起后 os._exit(0)
5. 计划任务 5 分钟周期守护会兜住"bat 执行失败"的情况
```

### 4.3 安全前提：升级包必须签名，不能只靠 checksum

现在的 `checksum` 是**服务端自己算的 SHA-256**，存放在 `upgrade_package.checksum`。这意味着：

> 攻击者拿下服务端（或拿到管理员令牌）→ 上传任意 exe + 让服务端算出正确的 checksum → 下发 → **全体终端以 SYSTEM 权限执行任意代码**。

`checksum` 只能防传输损坏，防不了"下发方就是攻击者"。必须加**离线签名**：

```
发布侧：signtool 或 minisign 用私钥签 exe → 生成 .sig 文件
Agent 侧：内置公钥，安装前验签，失败即拒绝并告警
私钥离线保管，不进服务器
```

同样的问题也存在于指令通道：`DELETE_FILE` / `TERMINATE_PROCESS` 可对任意路径/任意 PID 生效。**服务端失守 = 全网域控级横向控制能力**。指令通道至少要做到：目标白名单（只能删隔离目录下文件、只能杀告警关联进程）+ 签名 + 高危操作二次确认。

---

## 五、基线审计

### 5.1 现状：代码成体系，线上 0 条基线 = 从未启用

链路设计是完整的（这部分做得对）：

```
Agent (baseline_reporter.py)  ── 采集归一化 ──▶ POST /baselines/snapshot/{agentId}/{type}
                                                        │
                                    BaselineService.snapshotCompare
                                                        │
                              doCompare(基线项 vs 当前快照)
                                                        │
                                    recordDiff + shouldAlert(30 分钟冷却)
                                                        │
                                          ThreatServiceClient → 生成告警
```

服务端接口也齐：`learn` / `learn/complete` / `approve` / `import` / `manual` / `stats` / `diffs` / `active`。

**但线上实测**：

```
GET /api/v1/baselines?page=1&size=20   → total = 0
线上终端 2 台：AGENT-5D0068E6EBF74A7A / AGENT-6E7F041C785B48FD
```

Agent 每 30 分钟拉一次 `/baselines/active/{agentId}`，拿到空 → `offer()` 里 `if baseline_type not in self._active_types: return` → **一份快照都不上报**。

也就是说：基线页面上的统计卡片、偏差趋势图，全部展示的是"零数据"。功能上线至今没有被启用过。

### 5.2 缺陷 1：pid 参与"修改"判定，导致 PROCESS/PORT 每轮必报大量 modified

`baseline_reporter.py:139-146` 上报 PROCESS 项包含 `pid` 和 `username`：
```python
result.append({'name': ..., 'path': ..., 'pid': item.get('pid'), 'username': ...})
```
`saveItems` 把整个 JSON 存进 `item_data`；`doCompare` 用**全字段 equals** 判修改：
```java
if (!baselineData.equals(currentVal)) { result.modified.add(diff); }
```

进程的 `pid` 每次快照都不同（进程重启、重排），所以**每一个进程都会被判为 modified**。PORT 项的 `pid` / `processName` 同理。

后果：偏差趋势图永远是一条高位横线，"修改数"恒等于进程数。目前因为 `shouldAlert` 要求 `!result.added.isEmpty()`，不会引发告警风暴，但**审计报表完全不可读**。

**修法**：比对时只对"稳定字段"求差。在 `doCompare` 里按类型定义参与比较的字段集：
```java
Set<String> volatile = Set.of("pid", "cpuPercent", "loginTime");
Map<String,Object> b = baselineData.entrySet().stream()
        .filter(e -> !volatile.contains(e.getKey()))
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
// 用 b 与同样的 currentVal 过滤后比较
```

### 5.3 缺陷 2：基线是"每终端 × 每类型"独立，没有模板，无法规模化

`Baseline` 表主键维度是 `(agentId, type)`。`startLearning` 要求逐台调用：

```java
public Baseline startLearning(String agentId, String type, int durationHours)
```

前端"基线全网学习"从**当前列表已有记录**里取 agentId（`handleBatchLearning`：`baselines.value.map(b => b.agentId)`），首轮列表为空时无法使用 —— 先有鸡还是蛋。实际只能靠"定义新基线"逐个手工输入 `AGENT-XXXX`。

而且学习期前端写死 **168 小时（7 天）**，7 天后还得逐台审批（`PENDING_REVIEW` → `ACTIVE`）。100 台终端 × 5 类 = 500 次手工操作、7 天等待期。

这就是"0 条基线"的现实原因：**不是不会用，是用不动。**

### 5.4 缺陷 3：没有"该不该"的判定，只有"变没变"

自学习基线记录的是"这台机器当前是什么样"，不是"这台机器应该是什么样"。一台已经被入侵的机器，学习 7 天后会把后门进程/异常端口当作"合规基线"，之后任何变化都是"偏差"——**基线稳定在错误状态上，而且会主动给正常运维报偏差**。

这就是上次方案里说的"双轨"问题：自学习基线管"变没变"，模板基线管"该不该"。缺了后者，基线审计只能当变更记录用，不能当合规证据用。

### 5.5 完善路线（承接 `design_baseline_policy_compliance_v1.md`）

| 阶段 | 动作 | 验收标准 |
|---|---|---|
| **P0**（1 周） | ① 修 pid 参与判定；② `Baseline` 增加 `scope` 字段支持 `GLOBAL` 模板基线；③ 全网学习改为"模板基线一键应用到所有终端"，学习期可配 | 新增 1 条模板基线 → 2 台终端 5 分钟内进入 ACTIVE；PROCESS 偏差数 ≈ 真实变更数（不再恒等于进程数） |
| **P1**（2 周） | 模板基线内容替换为 CIS/等保条款映射（借 `dev-sec/windows-baseline` 的检查逻辑，Apache-2.0，可商用）；Agent 侧补 6 类原子事实采集 | 单台终端偏差项 ≤ 5 条且每条可解释；误报率 < 10% |
| **P2**（3 周） | 偏差 → 整改任务闭环（DRY_RUN → 执行 → 自动复验），审批流带审计日志 | 一条偏差从发现到复验通过全链路留痕，可导出合规报告 |

---

## 六、三方视角评估

### 6.1 使用维度（终端用户 / 运维人员）

**做得好**：三步部署（解压 → bat → 双击登记）；票据直链下载（不用等 63 秒）；`--collect-user` 解决了 session 0 界面不可见的实际问题。

**问题**：

| 痛点 | 影响 |
|---|---|
| 重装毁 agent_id | 运维不敢重装，升级靠"祈祷"（见 2.1） |
| 没有批量分发手段 | 500 台终端靠 U 盘/共享目录逐个双击，无静默安装参数 |
| 没有"装完是否正常"的自检 | 装完只打印 PID，用户不知道是否真在采集；建议加 `--selftest`：连通性 + 上报一次 + 打印结果 |
| 错误提示不落地 | `Agent 进程未运行，请查看 logs\agent.log` —— 普通用户不会去看日志。建议 popup + 一键打包诊断包 |
| 卸载不彻底 | 卸载只删任务和快捷方式，`C:\Program Files\XDR-Agent` 残留 22MB + 缓存（这是有意的，但没提示用户） |

### 6.2 设计维度

**系统性问题：三条链路都是"UI 有、后端有、Agent 无"的空壳。**

| 链路 | 前端 | 后端 | Agent | 状态 |
|---|---|---|---|---|
| 远程升级 | 上传/校验/灰度下发/任务流 | 完整 | **0 行** | 🔴 空壳 |
| 防护策略 | 4 组字段配置界面 | 完整 | 只读 3 个，`usb.enabled` 与 `commands.rules[].action:BLOCK` 未解析 | 🔴 空壳 |
| 合规建议 | 标准 + 一键加固 | 完整 | 4/6 项，缺防病毒与补丁 | 🔴 结论不可信 |
| 基线审计 | 学习/审批/偏差 | 完整 | 完整 | 🟡 未启用 |

这不是三个孤立的开发遗漏，而是**同一个流程缺陷**：功能验收只看"页面能点、接口 200"，没做"终端侧是否真的执行了"的端到端断言。建议把"配置了但未生效 = 测试失败"写进验收标准（上次方案里提过，这里再次强调，因为三条链路都栽在这上面）。

**架构层面两个建议**：

1. **控制面与执行面解耦**。现在指令、策略、基线元数据走三条不同的拉取通道（`policies/commands`、`policies/effective`、`baselines/active`），加起来每台终端每分钟 1 次请求。建议合并成一个 `POST /agent/sync`：一次请求返回 `{commands, policy, baselines, upgrade}`，带 `version` 做增量。终端 500 台时请求量下降 2/3，也让"升级任务下发"天然有了通道（见 4.2 第 1 条）。
2. **规则与判定下沉到服务端**。CIS/等保条款年年变，探针一年只能发一两次，规则必须热更新。Agent 只采原子事实（registry / command / file / wmi），服务端求值。这条上次方案里已详细写过，本次审计从"升级能力缺失"这个新角度再次印证——**没有热更新能力，规则就只能烧进 exe，每次改规则都要重新分发 22MB**。

### 6.3 运营维度（安全运营中心 / SOC）

**做得好的**：告警分级（CRITICAL/HIGH/MEDIUM）、`min_level` 降噪、断网补传 + 7 天过期丢弃、告警 30 分钟冷却去重——这些是真在考虑运营噪音的。

**关键缺口**：

| 缺口 | 现状 | 建议 |
|---|---|---|
| **无开箱即用内容** | 0 条基线、0 个策略模板、0 个升级包 | 交付时预置：1 套默认基线模板 + 1 套默认检测策略 + 当前版本升级包记录。让客户装完就能看到数据，而不是看到空页面 |
| **健康度不可见** | 无在线率、上报延迟、版本分布、采集成功率看板 | 加"终端健康"页：在线/离线/静默（心跳超 2 周期）、版本分布、最近 24h 上报量、补传队列积压 |
| **处置能力只有 3 种** | 杀进程 / 删文件 / 取证扫描 | 缺隔离主机（断网）、隔离文件（加后缀/改权限）、禁用账号。**告警详情页有"调查取证"按钮，但没有"隔离"**——这是 SOC 最常用的两个动作之一 |
| **无 MTTR 度量** | 只有告警列表 | 加告警生命周期：发现→确认→处置→关闭，统计 MTTA/MTTR、按规则统计误报率 |
| **无合规证据链** | 合规页是实时算分 | 需要"报告快照"能力：某日某时的合规状态存证 + PDF 导出，否则等保测评时拿不出历史证据 |
| **升级无灰度闸门** | `percent` 只按列表前 N 个截断，不是随机/分组 | 改为按标签/分组灰度，且失败率超阈值自动暂停（现在失败也只是记一条 FAILED） |

### 6.4 安全运营视角的三个"必须堵"

按可利用性排序，这三条比任何功能缺陷都严重：

1. **本地提权**（2.3）：Users 对 SYSTEM 程序的安装目录有 M 权限。任何普通账户 → SYSTEM。这个必须先修，成本 10 行 icacls。
2. **服务端失守 = 全网 RCE**（4.3）：升级包只校验 checksum，指令可删任意文件杀任意进程。需要签名 + 目标白名单。
3. **明文传输凭证**（`comm_manager.py:72` 已有 warning）：当前 `http://111.229.201.185:8000`，Agent 的 30 天 JWT 明文过公网。抓到即可冒充终端上报伪造资产/告警，或拉取指令。**建议至少给 8000 端口上 TLS（自签 + 终端预置 CA），成本远低于全站 HTTPS。**

---

## 七、优先级路线图

| 优先级 | 事项 | 工作量 | 理由 |
|---|---|---|---|
| **P0-1** | 修 `config.yaml` 覆盖（2.1） | 0.5d | 唯一"正常操作就出事"的缺陷 |
| **P0-2** | 安装目录授权收紧（2.3） | 0.5d | 本地提权，10 行代码 |
| **P0-3** | 加 TimeTrigger 守护（2.2） | 0.5d | 让"自愈"真正成立，验收可过 |
| **P1-1** | 升级闭环 4 件事（4.2） | 3.5d | 把空壳做成可用；也是后续推版本的唯一手段 |
| **P1-2** | 升级包签名（4.3） | 1.5d | 与 P1-1 一起做，否则等于开了个 RCE 通道 |
| **P1-3** | 基线 P0 三项（5.5） | 5d | 让已建好的能力真正跑起来 |
| **P1-4** | 预置默认内容 + 健康度看板（6.3） | 3d | 解决"装完看到空页面"的观感问题 |
| **P2-1** | 策略字段补齐（USB/BLOCK） | 5d | 目前配了不生效，比没有更危险 |
| **P2-2** | 合规 6 项补齐 + 左连接 | 3d | 让分数可信 |
| **P2-3** | Win7 最小可用版（3.4） | 3d | 只在客户明确要求时做 |
| **P2-4** | `/agent/sync` 合并通道 | 5d | 架构优化，终端上量后再做 |

---

## 八、附：本次审计用到的核对命令

```bash
# 内嵌 Python 版本（Win7 判定依据）
python -c "import re;d=open('dist/xdr-agent-win.exe','rb').read(6e7);print(re.findall(rb'python3[0-9]+\.dll',d))"

# Agent 端是否有升级实现（答案：空）
grep -rn "UPGRADE" --include=*.py xdr-agent/agent

# 网关是否放行 upgrades 给 AGENT 令牌（答案：没有）
grep -n "isAgentOnlyPath" -A 20 api-gateway/.../JwtAuthFilter.java

# 线上基线/升级实际数据（答案：基线 0、包 0、任务 0）
curl -H "Authorization: Bearer $TOKEN" http://111.229.201.185/api/v1/baselines?page=1&size=20
curl -H "Authorization: Bearer $TOKEN" http://111.229.201.185/api/v1/upgrades/packages
```
