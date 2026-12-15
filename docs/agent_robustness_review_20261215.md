# 终端 Agent 健壮性与跨平台适配评估

> 评估日期：2026-12-15　｜　对照版本：v2.13.1（线上）　｜　探针代码版本：2.3.2
> 范围：需求文件 / 设计文件 / 原型 → 程序实现 → 终端 Agent 的 Win7 / Win10 / Linux / 银河麒麟适配与稳定性

---

## 一、文档与实现总览

### 1.1 需求 / 设计 / 原型文件盘点

| 文件 | 定位 | 现状与偏差 |
|---|---|---|
| `docs/srs.md`（V1.0） | 最早的 XDR 产品需求草案 | 偏概念（Kafka/ES/ClickHouse/内核驱动），与当前轻量微服务实现差距大，已被 `srs2.md` 覆盖，建议归档并标注"历史稿" |
| `docs/srs2.md`（V4.0） | 正式需求规格 | 明确 Win7/10/11、麒麟 V10+、统信 UOS、欧拉、x86_64/ARM64/LoongArch；要求 TLS1.3+ 双向证书、内核级防卸载、7 天断网缓存、高危事件 <1s。**目前多数为"目标态"而非实现态** |
| `docs/agent功能清单.md` | 探针功能清单 + 基线思路 | 与 `srs2.md` 第 3.1 节基本同源；"进程基线补充端口关联"这一条未真正落到 Agent 数据 |
| `docs/prd/README.md` + `pages/` | 前端 10 页 PRD | README 链接的 `06-baseline-list.md`…`10-users.md` **不存在**，实际只有 `06-10-remaining.md` 合并稿；枚举写了 `KYLIN/UOS`，但 Agent 实际上报只有 `WINDOWS/LINUX` |
| `docs/product_design.md` | 产品详细设计（技术选型、Agent 功能编号 A-BASE/A-COLL…） | 写"Agent 核心 Python 3.10+""ARM64 交叉打包""LoongArch 用 Nuitka""A-BASE-007 防篡改 SHA-256 自动恢复""A-BASE-008 mTLS"——**均未实现**；Win7 实际用 Python 3.8（正确，但文档未区分产线） |
| `docs/详细设计.md` | 云管端业务与数据流 | 写基线键为 `Port \| Protocol \| ProcessName`，实现里服务端键是 `port \| protocol`、`processName` 被列入波动字段忽略；Agent 上报 PORT 时也没带 `processName` |
| `docs/roadmap.md` | 阶段规划 | 把国产化/麒麟适配放在 Phase 3（Planned），与当前"已要求交付"不一致 |
| `docs/optimization_backlog.md` 第四节 | Win7 采集缺口逐行核查（#13–#18） | **6 项在 2026-12-15 的代码里仍然存在**（见 3.2），尚未关闭 |
| `docs/部署说明.md` / `xdr-release-v2.13.0/部署说明.md` | 交付说明 | 只列 Win/Win7 两个探针包，却**没有 Linux 包**；而 `docs/XDR 平台部署安装手册.md` 又写"拷贝 `xdr-agent-linux` 后运行 `./install.sh` 配 systemd"——产物不存在，文档已失真 |
| `prototype/ops-insight/index.html` | 唯一原型（1644 行） | 只覆盖"运营分析智能体双视角"一个页面；其余页面无原型。实现反而多出管理视图、运营视图、智能问答、LLM 设置、下载页等，原型与实现已脱节 |

### 1.2 程序实现现状（端-管-云）

- **云端**：Spring Boot 3.2.3 微服务 10 模块（common + gateway + auth/asset/baseline/threat/policy/upgrade/compliance/insight），独立 MySQL 库 + Redis，无注册中心/MQ，服务间 RestTemplate。线上 v2.13.1 已运行。
- **前端**：Vue3 + TS + Vite + Element Plus + Pinia + ECharts；已实现登录、仪表盘、资产列表/详情（含时光机、入侵排查）、告警、基线、合规、策略、升级、下载、用户、管理/运营看板、智能问答、LLM 设置。已超出 `docs/prd` 范围。
- **终端 Agent**：`xdr-agent/` 约 5300 行 Python（不含 venv），已有：进程/主机/端口/额外/流量/取证 采集器，4688/auditd 命令监控、诱饵文件、USB 管控、4104 事件、基线快照、策略同步、合规检查、用户登记 GUI、断网 SQLite 缓存与补传、单实例互斥、看门狗、Windows 计划任务安装脚本。发布产物只有 `xdr-agent-win.zip`（25.7MB，Python3.12）与 `xdr-agent-win7.zip`（17.0MB，Python3.8）。

**功能覆盖粗表**

| 需求域 | Win10 | Win7 | Linux/麒麟 |
|---|---|---|---|
| 基础采集（进程/主机/端口） | 可用 | 可用 | 代码有，缺交付与验证 |
| 软件/USB/登录 | 可用（USB 依赖 PS3+） | **USB 静默为空**；登录可用但笨重 | dpkg 单一路径 / lsusb 当前态 / 仅当前会话 |
| 流量/DNS | scapy + Npcap 可选 | 刻意不带 scapy | 代码有，缺 libpcap/权限/打包 |
| 命令审计 | 4688 可用（需审核策略） | **无命令行字段，命令规则失效** | auditd 尾随，缺轮转处理与规则部署 |
| 勒索诱饵/4104 | 可用 / 可用 | 可用 / 系统不支持 | 诱饵只有 ~/Documents；4104 不适用 |
| 深度取证 | 计划任务/注册表/WMI 有降级分支 | **WMI 静默空；schtasks 中文表头取不到；DNS 缓存中文取不到** | 仅 crontab/systemd 浅层，文件残留恒空 |
| 基线/策略/合规/用户信息 | 可用 | 部分可用 | 策略 USB 不落地；合规仅 2 项；GUI 无头环境失败 |
| 远控响应 | TERMINATE/DELETE/取证扫描 | 同左 | 同左；无网络阻断/主机隔离 |
| 自保护/远程升级 | 仅计划任务拉起 + 配置哈希日志 | 同左 | 无服务守护、无升级 |

---

## 二、终端 Agent 现状拆解

1. **通信与离线**：`CommManager` 做 Bearer Token、401 重注册、失败入 SQLite（`event_cache`）、定时补传（每批 100 条）、坏库自愈；默认忽略系统代理。
2. **调度**：APScheduler `BlockingScheduler` 调度采集/心跳/指令/补传/取证/策略/合规。
3. **稳定性已有投入**：单实例互斥（Win 命名互斥量 / Linux flock）、`cache.db` 损坏备份重建、配置按行回写保留注释、日志多编码解码（`procutil.run_text`）、`CREATE_NO_WINDOW` 防黑窗、Win7/Win10 双产线、安装脚本 UAC 死循环修复。
4. **跨平台方式**：同一份源码 + `sys.platform` / `platform.system()` 分支 + `platform_info.capabilities()` 探测；Windows 专属依赖多处延迟 import；Win7 用 Python3.8 产线剔除 scapy。
5. **核心短板**：Linux/麒麟只有"代码分支"没有"交付物"；Win7 仍有 6 处静默空采集；采集失败与"确实没有"不可区分且能力不上报；通信/存储/看门狗的健壮性仍是"能跑"而非"可长期无人值守"。

---

## 三、问题与优化建议

### P0：数据可信度 / 交付阻断（先做）

#### P0-1 Linux 与银河麒麟没有可交付产物
- **现状**：`build_release.py` 只有 win10/win7 两个 variant；仓库没有 Linux spec、`install.sh`、systemd unit、rpm/deb 脚本；`xdr-release-v2.13.0/agent/` 只有两个 Windows zip。前端 `DownloadView.vue` 提供"Linux 探针 (x64)"，`UpgradeService.agentFileName("linux")` 返回 `xdr-agent-linux.zip`，点击必然报"探针文件不存在"。
- **建议**：
  - 在目标架构上构建（PyInstaller 不能跨架构）：x86_64、aarch64（飞腾/鲲鹏）、loongarch64（龙芯 3A5000+）；在**最老的 glibc 基线**（麒麟 V10 glibc 2.28 / 统信 20）或 manylinux2014 容器里构建，避免新版 Python/OpenSSL 依赖高版本 glibc。
  - 新增 `packaging/linux/install.sh`（识别 rpm/dpkg、检查 libpcap/auditd/系统架构、安装到 `/opt/xdr-agent`、写 systemd unit、`systemctl enable --now`、打印自检结果）与 `uninstall.sh`、`xdr-agent.service`（`Restart=always`、`RestartSec=3`、`Environment=PYTHONUNBUFFERED=1`、`After=network-online.target`、写日志目录权限）。
  - 以 `root` 运行或以 `AmbientCapabilities=CAP_NET_RAW CAP_NET_ADMIN CAP_DAC_READ_SEARCH` 运行；兼容麒麟 **KySec（kysec）安全模块**：说明可执行文件路径白名单/签名要求，安装脚本检测 kysec 状态并在文档中给出放行步骤；SELinux 同理。
  - 下载/升级服务的平台与文件清单同步，删除不存在的宣传，或在产物未出之前隐藏 Linux 入口。

#### P0-2 Win7 与中文系统仍有 6 处"静默空采集"（backlog #13–#18 核实仍在）
| # | 位置 | 现象 | 建议 |
|---|---|---|---|
| 1 | `agent/collector/extra_collectors.py:163` | USB 用 `Get-PnpDevice`（PS3+/Win8+）；Win7 抛错被裸 `except` 吞掉 → USB 恒空 | 改读 `HKLM\SYSTEM\CurrentControlSet\Enum\USBSTOR`（XP 起就有，含已拔出历史设备与序列号），同时作为 Win10 补充 |
| 2 | `agent/collector/forensic_collector.py:286` | WMI 订阅用 `Get-CimInstance`（PS3+），无降级 → Win7 恒空 | 降级 `Get-WmiObject -Namespace root/subscription`（PS2 自带）或 `wmic /namespace:\\root\subscription path __EventFilter` |
| 3 | `agent/collector/forensic_collector.py:169` | `schtasks /query /fo csv /v` 用英文列名 `Task To Run/TaskName/Author` 取值，中文系统表头是「要运行的任务/任务名/作者」→ **Win10 中文也恒空** | 按 CSV 列序号取值，或按中英双表头映射；用 `csv.reader` 按行索引 |
| 4 | `agent/collector/forensic_collector.py:96` | `ipconfig /displaydns` 降级只匹配英文 `Record Name` / `A (Host) Record`，中文为「记录名称 / A (主机) 记录」 | 中英双关键字匹配（`记录名称`、`A (主机) 记录` 等） |
| 5 | `agent/detector/command_monitor.py:222` | Win7 的 4688 无 `CommandLine`，直接 `continue`；1–3 秒短命进程（certutil/mshta/curl|powershell）完全漏采 | 用 4688 的 `NewProcessId` 触发，事件到达立即 `psutil.Process(pid).cmdline()` 补读；校验 `create_time` 与事件时间差 ≤5s 且进程名匹配，防 PID 复用污染 |
| 6 | `agent/core/platform_info.py` + `main.py:531` | `capabilities()` 只写本地日志，从不上报服务端；各处裸 `except: pass` 让"降级"和"确实没有"不可区分 | 建立采集状态契约 `{status: ok\|degraded\|failed, reason}`，随心跳上报 `capabilities` 与各采集器最近状态；前端资产详情展示能力徽标与降级原因 |

> 另：`main.py:575-581` 在无流量能力时 `traffic_collector=None` 仍塞进 `collectors`，每个采集周期都会抛 `'NoneType' object has no attribute 'name'` 记一条 ERROR。至少 `if collector is None: continue`，更该从能力上报里体现"未启用"。

#### P0-3 通信层：并发、阻塞与本地队列
- **现状**：`CommManager` 在采集线程、心跳调度线程、检测线程、用户登记线程中共用同一个 `requests.Session()`（不保证线程安全）；`post()` 同步重试 `retry_times × retry_delay`（默认 3×5s，叠加 15s 超时，单条最长约 60s）；调度器线程池只有 10 个 worker，断网时多个采集/补传同时阻塞会饿死心跳与指令；DNS 解析不受 `requests` timeout 约束。
- **建议**：
  - 网络发送与采集解耦：采集结果先进**有界内存队列 + 本地持久队列**，由独立网络线程/线程池消费；断网时熔断退避（10s→30s→60s→…上限 5min），恢复后按批补发；不要让"发不出去"阻塞"采不到"。
  - `requests.Session` 改为线程本地或每线程独立连接池；统一设置 `connect/read` 超时，并考虑单条事件的超时上限。
  - SQLite：所有连接统一 `PRAGMA journal_mode=WAL; busy_timeout=5000; synchronous=NORMAL`；只保留一个写线程或写队列，避免多线程 `database is locked`；对缓存加**容量上限**（如最大 50MB/20 万条，超限丢最旧并打日志），避免 7 天离线撑爆磁盘。
  - `IncrementalManager` 的 `cache_dir="cache"` 是相对当前工作目录（`agent/core/incremental_manager.py:13`），应改用 `get_base_path()`；Linux systemd 若未设 `WorkingDirectory` 会写错位置。

#### P0-4 外部命令超时与 PowerShell 兼容
- **现状**：`wevtutil` 两处无超时：`extra_collectors.py:233`（4624 登录查询）、`event_detector.py:54`（4104 查询）；`dpkg-query`/`lsusb`/`schtasks`/`net user` 也无超时。日志文件损坏或系统卡顿时，线程会永久挂住；`event_detector` 重启后 `last_record_id=0` 会重复上报最近 15 条。
- **建议**：所有 `run_text` 显式传 `timeout`（5–15s）；超时后 Windows 需连带结束子进程树（`taskkill /T` 或 Job Object）；PowerShell 统一加 `-NoProfile -NonInteractive -ExecutionPolicy Bypass`；4104 游标持久化到文件，避免重启重复告警；能用 `winreg`/WMI 原生 API 的不要起 PowerShell（Win7 上 PS 启动 1–2s，定期取证开销高）。

#### P0-5 64 位 ctypes 句柄截断与单实例互斥
- **现状**：`main.py:49-60` 调用 `CreateMutexW` 未设置 `argtypes/restype`，64 位下默认 `c_int` 会把 HANDLE 截断；`CloseHandle` 与 `GetLastError` 也可能作用在错误句柄上。`run_collect_user` 的 `GetConsoleWindow`（`main.py:351`）同样未声明 `restype` 为 `HWND`。
- **建议**：`kernel32.CreateMutexW.argtypes/restype = ...`、`CloseHandle.argtypes = [wintypes.HANDLE]`；`GetConsoleWindow.restype = wintypes.HWND`；单实例失败时区分"已存在"与"创建失败"并记录 GetLastError 码。

#### P0-6 看门狗"看而不护"与优雅退出
- **现状**：`AgentWatchdog` 只记日志：模块僵死不拉起、内存超 500MB 只告警（需求是常驻 ≤100MB）、配置哈希变化只打印"被篡改"；且启动时先建 watchdog 再注册写 `agent_id`（`main.py:441` vs `452`），`set_agent_id` 没调用 `update_baseline`，会误报篡改。主进程只捕获 `KeyboardInterrupt/SystemExit`，Linux systemd 发 SIGTERM 时不会停检测线程/关抓包/写日志。
- **建议**：
  - 注册 `signal.SIGTERM/SIGINT/SIGBREAK`，走统一 `shutdown()`：停调度器 → 停检测/嗅探线程 → flush 缓存 → 关 watchdog → 退出 0。
  - 看门狗记录各线程真实心跳；发现僵死先尝试重建，连续失败则**主动退出进程**交给 systemd/计划任务拉起（比永远"活着但不出数"可靠）；内存阈值改可配并与需求对齐（如 150MB 告警、300MB 退出重启）。
  - 配置完整性改为**启动时记录基线 + 写入配置后更新 + 只对非 Agent 回写字段告警**；exe/关键文件做哈希校验。

#### P0-7 远程升级探针侧零实现
- **现状**：upgrade-service 会创建 `PENDING` 任务，但 Agent 没有任何升级轮询/下载/校验/替换代码；任务永远 PENDING。`service.ps1` 升级时直接 `Copy-Item -Force` 覆盖正在运行的 exe 会被系统拒绝（共享冲突），且无回滚。
- **建议**：增加独立升级模块：定时拉取任务 → 下载到临时目录 → 验签（至少 SHA-256 + 发布方签名）→ 停服务/结束自身前释放进程锁 → 原子替换（Windows 可 `MoveFileEx(MOVEFILE_REPLACE_EXISTING)` 或先改名旧 exe 再写新文件）→ 启动自检失败回滚上一版本 → 上报状态 `DOWNLOADING/INSTALLING/SUCCESS/FAILED`。Linux 侧用 `install.sh --upgrade`/原子软链。

### P1：Linux / 银河麒麟适配深度与采集正确性

1. **平台识别**：`send_heartbeat` 用 `platform.system().upper()`，麒麟/统信都会上报 `LINUX`，前端 `KYLIN/UOS` 枚举永远用不上；`osVersion=platform.version()` 在 Linux 是内核版本而非发行版。解析 `/etc/os-release`（`ID=kylin|uos|euler`、`VERSION_ID`、`PRETTY_NAME`），映射 `KYLIN/UOS/EULER/LINUX`；`cpuArch` 区分 `x86_64/aarch64/loongarch64`，并上报内核版本与发行版名称。
2. **用户信息登记在 Linux 无解**：`agent/user_info/manager.py:10` 顶层 import `collector_gui`，而 `collector_gui.py:12` 顶层 `import tkinter`——无 `python3-tk` 的精简/服务器版直接 ImportError，被 main 吞掉且再也不会采集；有 tkinter 但无 `DISPLAY` 也失败。建议延迟导入 tkinter，增加 `--collect-user --cli`（交互式命令行）或读取 `agent.user` 配置/服务端预绑定，GUI 仅作桌面环境增强。
3. **软件清单**：`extra_collectors.py:147` 只跑 `dpkg-query`；麒麟服务器版/openEuler 多为 rpm（`rpm -qa --qf '%{NAME};%{VERSION}\n'`），需按 `/etc/os-release` 或命令存在性双路探测；Windows 注册表路径可保留。
4. **USB**：Linux 只有 `lsusb`（可能未安装，且仅当前设备、无历史）。建议 udev monitor（`pyudev` 或解析 `udevadm monitor`）+ `/sys/bus/usb/devices` + `/var/log/kern.log` 历史；可移动存储区分 mass storage；Windows 同步改 USBSTOR 历史。
5. **登录审计**：Linux 仅 `psutil.users()` 当前会话；用 `last -F -w`/解析 `/var/log/wtmp`（需处理二进制格式）、`journalctl _COMM=sshd` 或 auditd；Windows 保留 4624 但移到低频（如 5 分钟）并持久化游标，避免每 60s 起 `wevtutil`。
6. **Linux 持久化与取证覆盖面**（当前 `forensic_collector.py:327` 只有 `/etc/crontab` + `systemctl list-unit-files`）：
   - cron：`/etc/crontab`、`/etc/cron.d/*`、`/etc/cron.{hourly,daily,weekly,monthly}`、`/var/spool/cron/(crontabs)/*`；
   - systemd：`/etc/systemd/system/*.service` 读取 `ExecStart/ExecStartPre`、用户级 `~/.config/systemd/user`、`systemctl list-units --state=running`；
   - 其它：`/etc/rc.local`、`/etc/init.d`、`/etc/ld.so.preload`、`/etc/profile.d`、各用户 `~/.bashrc/.bash_profile/.ssh/authorized_keys`、PAM 配置；
   - 文件残留：`_check_file_residue` 的 `dirs` 只在 Windows 赋值（`forensic_collector.py:483`），Linux 恒空；补 `/tmp /var/tmp /dev/shm /home/* /root` 等近期可执行/脚本文件；
   - 账号：`/etc/passwd` 只看用户名；补 UID=0、空口令、可登录 shell、`/etc/sudoers.d`；
   - 补丁：Linux 返回 `[]`；可读 `rpm -qa | grep kernel`/`dpkg -l` 或 `uname -r`；
   - DNS：Linux 分支只读 `/etc/hosts`（`forensic_collector.py:104` 注释"简单模拟"）；真实解析缓存应从流量抓包（UDP/TCP 53）获得，或读 `systemd-resolved` 统计/`nscd`；
   - `_analyze_processes` 的 `sys_names` 全是 Windows 进程名，Linux 无路径伪装检测；补 `sshd/ssh/cron/systemd` 异常路径与 `/proc/<pid>/exe` 校验。
7. **auditd 命令监控**：`command_monitor.py:264-287` 以只读方式 tail `/var/log/audit/audit.log`，**logrotate 轮转后仍读旧 inode，会静默停止**；且未自动部署 audit 规则，麒麟默认未必记录 `execve`。建议：启动时写 `/etc/audit/rules.d/60-xdr.rules` 并 `augenrules --load`（或检测提示），tail 用 inotify 监听文件 rename/create 后重开；支持多行/多记录 EXECVE 解析；保留 `proctitle` 兜底。
8. **勒索诱饵**：`~/Documents` 在 Windows SYSTEM 下是系统账户目录、Linux 服务下是 `/root/Documents`，**真实用户勒索行为不会碰到**。应按终端所有本地用户目录 + 可配置目录部署（策略已支持 `watch_dir` 但只一个），并设置正确 ACL/属性；注意不要把诱饵放在会被前端/备份误删的位置。
9. **USB 管控**：`usb_control.py` 仅 Windows 注册表，Linux/Kylin `apply()` 直接返回 False 且无告警，策略看起来生效实则没有。至少上报 `unsupported` 状态到服务端；Linux 若要实现可用 udev 规则/`usbguard`，或明确在策略页标注"仅 Windows 支持"。
10. **主机信息采集**：`HostCollector.collect()` 中 `psutil.cpu_freq()` 在部分 ARM/麒麟内核会抛 `NotImplementedError`，整个 try 会返回 `{"error": ...}` 丢掉全部主机信息；把 cpu_freq、磁盘等逐项 try 降级，字段缺失用 `0/""` 而不是整体失败。
11. **流量采集**：Linux 需要 `libpcap` 与 `CAP_NET_RAW`（混杂模式 `promisc=True` 还需 `CAP_NET_ADMIN`）；`sniff()` 无 BPF 过滤，全量包进 Python 回调在低配麒麟/飞腾上 CPU 容易超 5%。建议加 BPF（如仅 IP + DNS/TCP SYN 采样或按策略开关），CPU 高时自动采样/降频；`TrafficCollector` 为 `None` 时不要加入 `collectors`。
12. **合规检查**：Linux 只有 `pwquality` 与 `auditd` 两项，且 `systemctl` 在非 systemd/minimal 环境失败；建议按 `srs2` 的 4+ 项补齐（SSH 配置、SUID、空口令、防火墙/内核参数），用 `os-release` 分支（麒麟 vs 统信路径差异）。
13. **性能/调度**：
    - `ExtraCollector`（软件全表注册表 + USB PS + 登录 wevtutil）每 60s 跑一次，过重；软件/登录/USB 应降到 10–30 分钟或事件驱动，进程/端口保持 60s；
    - `ProcessCollector` 的 `cpu_percent` 未先调用一次预热，恒定 0；需要百分比时维护前后两次采样；
    - `PortCollector` 每次 INFO 打印 10 行且日志字段名写成 `local_addr`（实际键为 `localAddr`）始终 None，日志刷屏/误导；
    - APScheduler 设置 `coalesce=True`、`max_instances=1`、`misfire_grace_time`，处理休眠唤醒与时钟跳变；
    - PyInstaller onefile 每次启动解压临时目录，Win7 机械盘+杀软下慢且易误报，考虑 `--onedir` 或精简依赖；打包体积已满足 ≤50MB。
14. **日志/缓存/磁盘**：日志 `10MB×5` 每个目录；Linux 建议 `logrotate` 或 journald `StandardOutput`；缓存库加体积上限与异常自检（`PRAGMA quick_check`）；磁盘剩余空间低于阈值暂停缓存并告警，防止写满系统盘。
15. **文件权限与凭据**：`.agent_token`、`.secret`、`cache.db` 存安装目录；Windows 安装脚本给 Users `(OI)(CI)RX`，`.agent_token/.secret` 可能被普通用户读取（JWT 可冒用上报、`.secret` 可解用户信息）；Linux 应设 `chmod 600`。建议令牌/密钥放受限 ACL 的子目录，或 Windows 用 DPAPI、Linux 用 root-only 目录；config.yaml 权限同管。

### P2：需求对齐与工程化

1. **需求与实现的"目标态"差距要显性化**：`srs2.md` 的 TLS1.3+ 双向证书、内核级防卸载、受保护进程、SHA-256 自动恢复、GZIP 压缩（`report_event` 实际 `compress=False`，GZIP 从未启用）、高危事件 <1s、1000 并发、7 天断网，以及响应动作（目前仅终止进程/删文件/取证扫描，无网络阻断与主机隔离）。建议建一份**需求-实现-验证状态矩阵**，把未实现项标 Planned/Deferred 并同步到 PRD/README/PPT，避免验收时对不上。
2. **自保护要诚实分层**：用户态能做的（计划任务/systemd 拉起、exe 签名校验、配置完整性、令牌权限、防双开、卸载需管理员）先做扎实；"内核级防卸载/防杀"需要驱动或 eBPF，明确列为二期，不要文档写成已具备。
3. **可观测性**：增加 `--doctor` / `--selftest` 命令输出 JSON（OS/发行版/架构/能力/各采集器状态/最近错误/缓存条数/配置校验），本地日志与心跳共用一份 `health` 结构；日志加模块字段与轮转大小配置；附"一键诊断包"脚本（日志+配置打码+能力快照）。
4. **测试与构建**：锁定 `requirements.txt`/分产线约束（Win7 的 Python3.8 需兼容版本的 cryptography/psutil，scapy 剔除）；CI 矩阵：Win10(x64)、Win7 SP1(x64)、麒麟 V10(x86_64/ARM64/LoongArch)；除现有 `agent_resilience_test.py` 故障注入外，加 24h 浸泡（内存/句柄/线程/日志增长）、弱网/断网/时钟回拨/磁盘满/杀软拦截用例；每次发版在真机/虚机跑通安装-注册-采集-上报-卸载闭环。
5. **文档治理**：修复 PRD 断链；把 `srs.md` 标为历史稿；把 `docs/部署说明` 与 `docs/部署安装手册` 的 Linux 章节改为与产物一致；原型补全或标明"仅运营分析原型"；`optimization_backlog.md` 关闭项打勾留档。
6. **基线口径**：设计写 `Port|Protocol|ProcessName`，实现是 `port|protocol` 且忽略 `processName`；Agent 上报 PORT 时也未带 `processName`（`main.py:190-196`）。若需要"端口关联进程画像"，至少把 `processName` 带入快照并在服务端用独立画像字段比对，否则文档改回实际口径。

---

## 四、建议实施顺序

**第 1 批（约 1 周，止血）**
- 修 Win7/中文 6 处静默空采集（USBSTOR、WMI 降级、schtasks 按列、DNS 中英、短命进程 cmdline、capabilities 上报）
- 所有外部命令加超时 + PowerShell `-NoProfile -ExecutionPolicy Bypass`；修 `None` 采集器刷错误
- 修 64 位 ctypes 句柄、SIGTERM 优雅退出、`IncrementalManager` 路径、cache WAL + 容量上限
- 文档/下载页先与事实对齐（Linux 包未出前不提供下载，或先出包）

**第 2 批（约 2–3 周，Linux/麒麟可交付）**
- Linux 三架构构建 + `install.sh` + systemd + 权限/kysec 说明；下载/升级服务接入 `xdr-agent-linux.zip`
- os-release 平台识别（KYLIN/UOS/EULER）、无头用户信息、rpm/dpkg、udev USB、wtmp/auditd 登录、Linux 持久化/文件残留/补丁/DNS
- auditd 规则部署与轮转兼容；诱饵多用户目录；USB 策略 Linux 显式 unsupported

**第 3 批（约 3–4 周，长期稳定）**
- 通信与采集解耦（持久队列 + 熔断退避 + 线程本地 session）
- 看门狗主动重启 + 资源阈值；日志/缓存治理；性能调度拆分
- 远程升级端到端（验签/原子替换/回滚/状态回执）

**第 4 批（按验收节奏）**
- 响应动作补齐（网络阻断/主机隔离/USB 隔离）与自保护增强
- 诊断工具、CI 真机矩阵、浸泡测试、需求-实现-验证矩阵与 PRD/原型同步

---

## 五、跨平台验收建议（每项在真机/虚机打勾）

| 检查项 | Win7 SP1 | Win10/11 | 麒麟 x86_64 | 麒麟 ARM64 | 麒麟 LoongArch |
|---|---|---|---|---|---|
| 安装/卸载/开机自启/被杀拉起 | ☐ | ☐ | ☐ | ☐ | ☐ |
| 单实例（手工双击+服务并存） | ☐ | ☐ | ☐ | ☐ | ☐ |
| 心跳上线、平台/发行版/架构显示正确 | ☐ | ☐ | ☐ | ☐ | ☐ |
| 进程/端口/主机/软件采集非空 | ☐ | ☐ | ☐ | ☐ | ☐ |
| USB/登录/计划任务（含中文系统） | ☐ | ☐ | ☐ | ☐ | ☐ |
| 命令审计（4688 或 auditd） | 仅进程名（如实标注） | ☐ | ☐ | ☐ | ☐ |
| 流量/DNS（或明确降级原因） | 不支持（如实标注） | ☐ | ☐ | ☐ | ☐ |
| 深度取证各维度（非静默空） | ☐ | ☐ | ☐ | ☐ | ☐ |
| 断网 24h 缓存不丢、恢复补传、库不锁 | ☐ | ☐ | ☐ | ☐ | ☐ |
| 策略生效（命令规则/USB/检测等级） | 部分（如实标注） | ☐ | 部分 | 部分 | 部分 |
| 用户信息登记（GUI 或 CLI） | ☐ | ☐ | CLI | CLI | CLI |
| 内存/CPU 占用与 24h 稳定性 | ☐ | ☐ | ☐ | ☐ | ☐ |
