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

## 四、已在本轮修掉、留档备查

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
