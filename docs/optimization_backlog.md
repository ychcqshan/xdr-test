# 后续优化清单

记录 v2.2.0 之后仍然存在的能力缺口与优化点，按影响面排序。每条都写明"现状 / 影响 / 建议做法"，便于直接排期。

---

## 一、功能缺口（用户可感知"点了没反应"）

### 1. 用户管理的写操作未接入
- **现状**：列表已接 `GET /auth/users`，但新增用户、编辑、启用/禁用、删除仍只弹提示（`addUser()` 提示"功能开发中"，`toggleUser()` 只弹成功提示），后端也只有 `POST /auth/users`。
- **影响**：管理员无法真正维护账号，页面看似完整实则只读。
- **建议**：auth-service 补 `PUT /users/{id}`、`PUT /users/{id}/status`、`DELETE /users/{id}`；前端接上并做二次确认。删除建议走逻辑删除，保留审计痕迹。

### 2. 组织架构树仍是静态数据
- **现状**：`UserView.vue` 的 `orgData` 为硬编码四级树，"新增部门"只弹提示。
- **影响**：部门与资产的 `unitLevel1~4` 没有数据源对应关系，资产归属无法按组织聚合。
- **建议**：新增 `asset_group` 表的 CRUD 接口（表已存在），资产页与用户页共用同一棵树。

### 3. 策略只落到"检测参数"，未落到"管控动作"
- **现状**：`PolicySync` 会把命令检测等级、告警等级、勒索开关应用到 Agent，但 USB 准入（`usb.enabled/mode/scope`）与诱饵路径（`ransomware.honeyfilePath`）只存进 content JSON，Agent 未消费。
- **影响**：页面上开启"USB 只读/阻断"不会真正限制终端外设，属于"看起来生效"。
- **建议**：Agent 侧增加外设管控模块（Windows 走注册表 `USBSTOR` 或 SetupAPI 拦截），或至少把 `honeyfilePath` 传给 `RansomwareDetector` 的 `watch_dir`；无法实现的项在页面上标注"仅审计"。

### 4. 合规检查覆盖面偏窄
- **现状**：`ComplianceChecker` 目前 4 项（Windows：口令复杂度、锁定阈值、进程审核、自启动项），标准里定义的 `ANTIVIRUS`、`PATCH_LEVEL` 尚未实现。
- **影响**：合规得分只反映部分项，容易被误读为整体合规水平。
- **建议**：补 WMI `SecurityCenter2` 查杀软、`systeminfo`/注册表查补丁级别；检查项与 `compliance_standard.content` 的 key 保持一一对应。

### 5. 资产详情的硬件信息有硬编码兜底
- **现状**：`AssetDetailView.vue` 中 CPU 型号兜底为 `'Intel(R) Core(TM) i7-10700K'`、架构写死 `x86_64 / x64`。
- **影响**：采集缺失时展示的是假型号，误导排查。
- **建议**：兜底改为 `--`，架构取 `asset.cpuArch`。

---

## 二、数据与语义

### 6. 概览统计卡的指标语义
- **现状**：「待处理威胁」取 `alerts.stats.new`，「情报事件流」取 `total`（累计告警）。文案与指标不完全对应。
- **建议**：文案改为「未处置告警」「累计告警」，或后端补"事件流条数"。

### 7. 用户最后活跃时间缺失
- **现状**：`user_info` 表无 `last_login` 字段，前端该列恒为 `-`。
- **建议**：登录成功时更新 `last_login`，前端展示真实时间。

### 8. 资产时间线一次拉全量
- **现状**：`GET /assets/{agentId}/timeline` 返回该时刻全部 ACTIVE 记录（本机实测 2667 条），用于"时光机"还原完整快照。
- **影响**：首次加载 1-2 秒，弱网下明显。
- **建议**：保留全量语义，但支持 `assetType` 过滤 + 前端分批请求；或服务端做 gzip 压缩输出。

---

## 三、工程与体验

### 9. 前端首屏体积偏大
- **现状**：`DashboardView` 与主包各约 1.1MB（gzip 375KB），主要来自 echarts 全量引入。
- **建议**：改为按需引入（`echarts/core` + 实际用到的图表类型），并做 `manualChunks` 分包。

### 10. Agent 打包环境不可复现
- **现状**：`pip` 无法访问外网，exe 用本机 Anaconda 依赖打出；`requirements.txt` 未锁定版本号。
- **建议**：在可联网环境用 `pip freeze` 锁定版本并重建一次，产出可复现构建；CI 里固定 Python 3.11 + PyInstaller 版本。

### 11. 策略变更无审计
- **现状**：`POST /policies` 只递增版本号，没有记录"谁在什么时候把哪一项从 A 改成 B"。
- **建议**：新增 `policy_change_log` 表，由 policy-service 在保存时写入；页面上提供"变更历史"抽屉。这是等保合规审查的常见要求。

### 12. 部署脚本仍是前台常驻模式
- **现状**：`start-backend.ps1` 通过 `Start-Process` 拉起 8 个 java，被工具会话回收时会连带退出。
- **建议**：提供 `scripts/install-service.ps1`（NSSM/WinSW）注册为 Windows 服务，支持开机自启与崩溃重启；Linux 侧提供 systemd unit。当前 WMI、schtasks 两条路径在本机被安全策略禁用，需在有管理员权限的机器上实施。

---

## 四、Win7 终端采集缺口（2026-12-10 逐行核查）

背景：Win7 产线已可运行，但"能启动"与"能支撑入侵痕迹排查"是两件事。以下 6 项均在探针侧，不改库、不改服务端。核对方法是把每个采集器拆开看它在 Win7 上依赖什么 API。

### 13. USB 设备接入史在 Win7 恒空
- **位置**：`agent/collector/extra_collectors.py:163`
- **现象**：`_get_usb_devices()` 依赖 `Get-PnpDevice`（PnpDevice 模块，Windows 8 / PS 3.0 起才有）。Win7 出厂 PS 2.0 无此 cmdlet，`run_text` 抛 `CalledProcessError` 后被裸 `except: pass` 吞掉，返回空列表且不留日志。
- **影响**：USB 基线变成空基线（服务端 ACTIVE 但明细 0 条），USB 告警永不触发。摆渡攻击、数据外带的痕迹完全不可见——这是 Win7 资产"看起来干净"的主因之一。
- **建议**：改读 `HKLM\SYSTEM\CurrentControlSet\Enum\USBSTOR`（XP 起就有，记录**所有历史接入过的存储设备**，含序列号与首次接入时间）。对取证而言比 `Get-PnpDevice` 更强，因为它保留已拔出设备。建议两个平台都改。
- **工时**：3h　**优先级**：P0

### 14. WMI 永久事件订阅在 Win7 恒空
- **位置**：`agent/collector/forensic_collector.py:290`
- **现象**：`_check_wmi_subscriptions()` 用 `Get-CimInstance`（PS 3.0+），Win7 无此 cmdlet，且该函数**没有降级分支**。
- **影响**：T1546.003（WMI 事件订阅持久化）在 Win7 上完全检测不到。Win7 恰恰是这类无文件持久化的高发平台。
- **建议**：改 `Get-WmiObject -Namespace root/subscription`（PS 2.0 自带）或 `wmic /namespace:\\root\subscription path __EventFilter get /format:csv`。
- **工时**：2h　**优先级**：P0

### 15. 计划任务降级分支在中文系统取不到值
- **位置**：`agent/collector/forensic_collector.py:169`
- **现象**：`Get-ScheduledTask` 失败后降级为 `schtasks /query /fo csv /v`，但按 `row.get("Task To Run")` / `row.get("Author")` / `row.get("TaskName")` 取列。中文系统 CSV 表头是「要运行的任务 / 作者 / 任务名」，全部返回 `None`。
- **影响**：**中文 Win10 同样为空**，不只 Win7。计划任务持久化（T1053）在国内环境基本无数据。
- **建议**：按列序号或双表头映射取列，不依赖表头文字。
- **工时**：2h　**优先级**：P0

### 16. DNS 缓存降级分支在中文系统恒空
- **位置**：`agent/collector/forensic_collector.py:96`
- **现象**：降级解析 `ipconfig /displaydns` 只匹配英文 `Record Name` / `A (Host) Record`，中文输出是「记录名称」/「A (主机) 记录」。
- **影响**：外联域名痕迹在中文系统为空，**Win10 同样受影响**。
- **建议**：中英双关键字匹配。
- **工时**：1h　**优先级**：P1

### 17. 短命进程的命令行必然漏采
- **位置**：`agent/collector/process_collector.py:22`，触发侧在 `agent/detector/command_monitor.py`
- **现象**：Win7 的 4688 没有 `CommandLine` 字段，只能靠 60 秒周期快照读 PEB 拿命令行，两次快照之间起停的进程拿不到。
- **影响**：`certutil -urlcache` / `mshta` / `curl | powershell` 这类 1–3 秒完成的下载执行链整条丢失——而这正是攻击载荷的典型形态。**Win7 上"看得见的很全，看不见的最可疑"**。
- **建议**：用 4688 的 `NewProcessId` 做触发，事件到达时立刻 `psutil.Process(pid).cmdline()` 补读。必须校验 `create_time` 与事件时间差 ≤5s 且进程名匹配 `NewProcessName`，否则 PID 复用会把命令行记到别的进程上，污染取证结论。
- **工时**：4h　**优先级**：P1

### 18. 采集失败不可见，缺口被误读成"没有问题"
- **位置**：全部采集器 + `agent/core/platform_info.py`
- **现象**：各处裸 `except: pass`，采集失败返回空列表，与"确实没有该项"无法区分；`capabilities()` 全项目只在 `main.py:38` 出现，**只打印本地日志，从不上报服务端**。
- **影响**：控制台看到"这台机器没有 DNS 记录 / 没有 USB 设备"，会被当成安全结论而不是采集故障。这比缺能力更危险。
- **建议**：每个采集项返回 `{status: ok|degraded|failed, reason}`；`capabilities` 随心跳上报；资产详情页展示能力徽标，报表标注数据完整度。
- **工时**：6h　**优先级**：P0（把"降级"从隐性缺陷变成显性契约的前提）

> 合计约 18h（2.5 人日）。其中 #13–#15 是"必查项静默为空"，应优先于任何新增功能。

---

## 五、已在本轮修掉、留档备查

| 问题 | 结论 |
|---|---|
| 策略保存只弹提示不落库 | 已接 `GET/POST /policies`，版本递增已验证 |
| 合规页整页演示数据 | 已接真实结果，配套 Agent 检查器 |
| 用户页 3 个假用户 | 已接 `/auth/users` |
| 下载页 404 + 硬编码 IP + 不存在的 `--silent` | 改走后端下发接口 |
| 健康分配色反了（90 分显示红色） | 已修正为 ≥80 绿 / ≥60 黄 / 其余红 |
| 缺失心跳显示成"刚刚在线" | `formatDateTime` 对空值返回空 |
| 配置回写冲掉注释 | 改为按行替换 agent 段标量 |
| 发布包混入 `.agent_token` 与测试 agent_id | 已清理，交付前需再核查一次 |
