# 更新记录

版本号规则：`v2.x.y`，功能迭代升次版本号，问题修复升修订号；提交信息与本节保持一致。

## v2.2.3（2026-12-04）前端显示错乱修复与 UI 底座补齐

本轮问题大多不是单个页面的写法问题，而是**全局样式缺失或过度覆盖**导致的全站性缺陷，修在 `style.css` 后多个页面同时受益。

**修复 · 全局按钮被过度覆盖（合规/升级表格重叠的根因）**

`.el-button--primary` 用 `!important` 写了 `padding: 12px 28px`、圆角 14px、胶囊阴影，但**没有排除文字按钮**。于是表格里的 `<el-button link type="primary">`（一键加固 / 校验 / 灰度下发）全被撑成 12×28 的大号紫块，把列宽顶破、盖住相邻单元格，表现为"列标题重叠、文字压在一起"。

- 选择器改为 `.el-button--primary:not(.is-link):not(.is-text)`，文字按钮恢复紧凑形态
- 新增 `.el-button--small` 的独立内边距（6px 14px），表格内实心按钮不再撑高行
- 补 `is-plain` 变体：浅紫底 + 紫字，与实心主操作形成层级（此前「刷新」和「上传升级包」长得一模一样）
- 补 `.elite-button.tertiary`、`.shadow-btn`、`.elite-table`、`.elite-dialog`、`.elite-form` 等此前**完全没有定义**的骨架类

**修复 · 全站间距工具类空转**

`mb-10`（14 处）、`mr-2`（8 处）、`mt-1`（8 处）等 class 在各页面模板里大量使用，但**没有一处定义**，一直是无效果的死类。已在全局按 4px 基数补齐 mt/mr/mb/ml/my 与 p/px/py/pb 系列。

**修复 · 合规建议页**

三张统计卡内容互相挤压、被卡片下边界裁切。根因是 `.chart-info` 用 `position: absolute` 且父容器 `.chart-container` 没有高度，绝对定位元素把父容器压成 0 高，文字溢出卡片。

- 三张卡改为 flex 纵向布局，`.stat-card` 撑满列高，`min-height: 200px` 保证等高等宽
- 仪表盘改用 `:show-text="false"`，中心数值由 `.gauge-center` 覆盖（父容器有真实高度，不再塌陷）
- 卡片标题限制两行 + 徽章 `white-space: nowrap`，长标题（等保 2.0 三级-终端安全）不再与徽章重叠
- 「一键加固」改为小号实心按钮、**白字**（#4F46E5 上对比度 6.3:1），通过项自动置灰
- 「受影响资产」原本点出"资产详情过滤开发中"的占位提示，改为跳转资产台账

**修复 · 远程升级页**

两栏各占 `span="12"`，表格只有约 500px 宽，却要塞 5 列（最小总宽 626px），导致列标题重叠、`fixed="right"` 的操作列浮在「变更说明」文字上。

- 改为纵向堆叠（各占整行），表格宽度翻倍，列宽重新分配
- 「变更说明」列 `min-width: 320`，单元格最多两行、超出省略，完整内容走 `title` 悬浮
- 操作列去 `fixed`，改为「校验」（描边）+「灰度下发」（主色实心）两个并排小按钮
- 新增 `formatDateTime`，`2026-12-03T17:08` 统一显示为 `2026-12-03 17:08`

**修复 · 其它页面**

- 防护策略页：`.header-actions` 缺 flex 定义，「当前版本 v4」被「保存并下发」按钮压住，已分离
- 用户管理页：`.el-select` 自身无宽度（只有内部 wrapper 设了 160px），角色下拉被压成空白小方块，占位文字不可见
- 基线审计页：「最近偏差」卡片直接渲染 ISO 串，`2026-12-03T13:06:42` 带 `T` 且溢出卡片右边界

**修复 · 用户真实姓名乱码（双重编码）**

用户表 `real_name` 存成了 `ç³»ç»Ÿç®¡ç†å‘˜`，十六进制以 `C3A7C2B3` 开头 —— `系统管理员` 的 UTF-8 字节被当成 Latin-1 又编码了一次。已用 `CONVERT(CAST(CONVERT(col USING latin1) AS BINARY) USING utf8mb4)` 还原，全库排查仅此一行受影响。

根因是 `init.sql` 建库建表都声明了 `utf8mb4`，但**没有 `SET NAMES utf8mb4`**，用 `mysql -e "source init.sql"` 执行时客户端连接是 latin1，中文被二次编码。已补 `SET NAMES utf8mb4`，并把 7 个服务的 JDBC `characterEncoding` 从 `utf8`/`utf-8` 统一为 `utf8mb4`。

**验证**：`vue-tsc --noEmit` 通过；浏览器逐页复核合规 / 升级 / 资产 / 告警 / 策略 / 用户 / 基线 / 下载 8 个页面，确认统计卡等高、表格列不重叠、按钮白字清晰、时间格式统一、乱码消除。

## v2.2.2（2026-12-04）页面巡检发现的显示缺陷修复

按 `docs/local_test_guide.md` 的 6.2 清单用真实浏览器逐页巡检，修掉 4 处前端显示问题：

- **顶栏用户名显示成 `undefined`**：登录响应里的用户名字段是 `loginName`，前端取的是 `data.username`，拿到 `undefined` 后又被写进 localStorage，成了字符串 `"undefined"`，从此每次读缓存都显示出来。改为按 `loginName → username → realName → 输入值` 兜底，并过滤历史遗留的 `"undefined"` / `"null"` 脏值。
- **资产卡片心跳时间未格式化**：后端返回 ISO 串 `2026-12-04T17:41:49`（用 `T` 分隔），原实现 `split(' ')[1]` 取不到值会原样输出整串。改用 dayjs 解析，卡片显示 `12-04 17:46`。
- **概览统计卡的环比百分比是写死的**：`2.1% / 0.5% / 12.4% / 8.7%` 四个数字来自代码常量，与真实数据无关，会误导态势判断。改为服务端未提供环比时不渲染，同时给标签加 `white-space: nowrap`，避免卡片变窄后「待处理威胁」折成两行。
- **下载页探针版本号写死 `v2.1.0`**：与实际产物（v2.2.1）不一致，改为 `agentVersion` 变量并注明需与 `comm_manager.py` 的 `AGENT_VERSION` 同步。

**巡检结论（未发现问题的项）**：卡片/列表视图切换、勾选导出与全量导出（CSV 带 BOM、15 行数据、Excel 中文正常）、资产画像六项指标与指纹、策略加载与保存（版本 v3 → v4 即时递增）、合规检查项与通过率、升级包列表与校验入口、用户列表、告警列表 38 条。

**已知限制**：基线页当前仅 6 条记录，未触发分页控件，翻页逻辑未在浏览器实测；资产磁盘字段为空时卡片显示 `--`，属数据未上报而非渲染缺陷。

## v2.2.1（2026-12-03）修复终端代理劫持导致上报超时

**修复 · Agent 通信被系统代理劫持**
- 现象：终端上 Agent 持续报 `HTTPConnectionPool(host='127.0.0.1', port=7897): Read timed out`，事件全部堆在本地缓存里反复重试，服务端收不到资产、告警与合规结果。
- 根因：`requests.Session()` 默认 `trust_env=True`，会读取 `HTTP_PROXY` / `HTTPS_PROXY` 与 Windows 注册表代理设置。终端装了 Clash / Mihomo 这类代理软件（默认本地端口 7897）时，Agent 的管控流量被一并转进本地代理，于是出现「连接建得起来但拿不到响应」的读超时。
- 修复：管控流量默认直连，不再沿用系统代理（`comm.trust_env: false`）；确需经代理访问服务端的场景用 `comm.proxy` 显式指定，例如 `http://127.0.0.1:7897`。
- 启动时打印处置结果：检测到系统代理会明确提示「Agent 管控流量改为直连」，现场排障不必再猜。

**修复 · 请求超时可配**
- 新增 `comm.timeout`（默认 15s），注册、事件上报、缓存补传统一使用；原先硬编码 10s，弱网或跨地域部署下偏紧。

**其他**
- Agent 版本号对齐发布版本（`2.1.0` → `2.2.1`），服务端资产详情不再显示落后版本。

**验证**
- 死代理对照实验：默认 Session 请求报 `ProxyError`，修复后同一目标返回 HTTP 401，确认已绕过代理直连。
- 打包 exe 在 `HTTP_PROXY` 指向死端口的环境下实测：注册成功、心跳成功、策略应用 v3、资产上报 477 项。
- 配置回写（含 `re_register: true` 换 ID 路径）：注释、空行与字段顺序完整保留，仅 `agent_id` 与 `re_register` 两行变化。

## v2.2.0（2026-12-03）资产台账与静态功能真实化

**新增 · 资产台账**
- 资产页新增卡片式台账视图（可与列表视图切换），卡片展示主机名、IP、单位/责任人、内存磁盘架构、健康分与在线状态，点击进入详情。
- 详情页新增「资产画像」区：健康分仪表、进程/端口/软件/USB/基线偏差/活跃告警六项指标、资产指纹与使用人信息。
- 新增 `GET /api/v1/assets/export`：按当前筛选条件导出 CSV（带 BOM，Excel 直接打开），支持 `ids` 导出勾选项；列表与导出共用 `buildAssetQuery`，避免筛选条件两处漂移。

**修复 · 静态功能接真实数据**
- 策略页：原先 `saveAllPolicies()` 只弹「已成功下发」提示、`onMounted` 里只有一行注释，策略从不落库。现改为加载 `GET /policies`、保存 `POST /policies`，并显示当前版本号。
- 合规页：整页 `findings` 为硬编码演示数据（含 `10.0.2.15`、`password.txt` 等痕迹）。现改为按资产拉取 `GET /compliance/results/{agentId}`，解析 details 渲染，支持导出 CSV 报告。
- 用户页：3 个写死用户改为 `GET /auth/users`，角色中英文映射、关键字与角色筛选生效。
- 概览页：趋势图与等级分布图原为硬编码数组，现接 `GET /alerts/stats` 的 `trend7d` / `byLevel`，无数据日期补 0。
- 下载页：原先指向 `/downloads/xdr-agent-win.exe`（public 与 nginx 均无此目录，点击必然 404），安装命令还写死 `111.229.201.185` 且 `--silent` 参数在 Agent 中并不存在。现改为走后端 `GET /api/v1/upgrades/agent/{platform}` 下发。

**新增 · 后端能力**
- `GET /api/v1/upgrades/agent/{platform}`：直接下发探针产物，路径由 `XDR_AGENT_DIR` 配置，缺文件时返回明确路径提示而非裸 404。
- 基线列表支持分页：`GET /baselines?page=1&size=20` 返回分页结构，不传 page 保持原数组行为（兼容脚本）。
- 合规结果上报时 `standardId` 留空则自动绑定默认标准，Agent 无需访问用户态的标准列表接口。

**新增 · Agent**
- `PolicySync`：定时拉取 `GET /policies/effective/{agentId}`，按版本号变化应用命令检测等级、告警推送等级与勒索防护开关；拉取失败保留上一次生效配置。
- `ComplianceChecker`：Windows 检查口令复杂度、登录锁定阈值、进程创建审核、自启动项数量；Linux 检查 pwquality 与 auditd。读不到实据判 WARNING 而非 FAIL，避免误伤。
- 网关补齐 Agent-only 路径：`POST /compliance/results`、`GET /policies/effective/*`，并对 effective 路径做归属校验。

**修复 · 配置与体验**
- `save_config` 改为按行替换 agent 段标量，保留用户注释与字段顺序（原先 `yaml.dump` 整体重写，注释、空行、顺序全丢）。
- 健康分配色纠正：`riskScore` 实为 100 减扣分的健康分，原前端 `>70` 显示红色，会把健康终端标成高危。
- 详情页 `formatDateTime(undefined)` 会返回当前时间，导致缺失心跳的资产显示成「刚刚在线」，已修正为空。
- 请求默认超时 10s → 20s，并对 blob 响应跳过 `code` 校验（原先导出/下载会因无 `code` 字段被误判失败）。

**测试**
- 冒烟 29/29 通过；新增验证：资产 CSV 导出、基线分页、探针下载（26MB PE）、策略保存版本递增、合规结果落库、策略实时应用。

## v2.1.0（2026-12-03）P1 功能闭环：基线比对服务端化、检测分级、升级包校验

**后端 · 基线闭环**
- 基线比对整体搬到服务端：新增 `POST /api/v1/baselines/snapshot/{agentId}/{type}`（Agent 上报全量快照，服务端比对并落库）、`GET /api/v1/baselines/active/{agentId}`（Agent 查询生效基线类型）、`GET /api/v1/baselines/diffs/{agentId}`（偏差趋势与 Visual Diff）。比对键只在 `BaselineService.buildItemKey` 一处维护，避免两端规则漂移造成「永久全量偏差」。
- 新增 `baseline_diff` 表与 `BaselineDiffMapper`，记录每次比对的 added/removed/modified 与明细 JSON；`getBaselineStats` 改为真实统计（生效基线数、近 7 天偏差、按类型分布、最近一次比对），安全评分不再恒为 0。
- 修正 PORT 类型比对键：由 `port|protocol|processName` 改为 `port|protocol`，否则同一端口换进程会被算成「新增 + 缺失」两条偏差。
- 基线偏差告警加 30 分钟同 Agent 同类型冷却，并新增 `ThreatServiceClient` 向威胁服务投递 `BASELINE_DIFF` 事件。

**后端 · 检测与告警**
- 威胁服务新增 `ALERT` 事件处理：`generateRuntimeAlert()` 按 `severity` 定级、事件类型映射为 `SUSPICIOUS_COMMAND` / `RANSOMWARE` / `FILELESS` 等，同 Agent 同标题 5 分钟内只落一条告警，避免 PowerShell 4104 之类的高频事件灌满告警台。
- 修复 `generateBaselineAlert()` 读取外层 map 取不到嵌套 `totalDiff` 的问题（Agent 真实上报的基线事件此前永远不会建告警）。
- 修复 asset-service 调用基线统计的路径单复数错误（`/baseline/stats` → `/baselines/stats`），此前返回 404 只留一行 `NoResourceFoundException`。

**后端 · 网关**
- Agent-only 路径新增基线快照与生效基线查询；修复 `agentIdMatchesPath` 的路径段下标错位（`segments[4]` 实际取到字面量 `snapshot`），该缺陷会让 Agent 的基线回调恒定返回 403。

**后端 · 升级包**
- 上传即计算 SHA-256：`upgrade_package.checksum` 为 NOT NULL，改为先生成主键、写盘算哈希再入库，落库失败时清理孤儿文件。
- 新增下载接口（响应头回传 `X-Checksum-SHA256`）、重新校验接口、按百分比灰度下发并跳过重复任务；上传大小上限 512MB，存放路径可配。

**Agent**
- 新增 `BaselineReporter`：启动拉取生效基线类型，采集后按类型归一化上报全量快照，md5 去重 + `min_report_interval` 节流，服务端无生效基线时静默跳过。
- 修复 `main()` 的 `global` 声明漏掉 `baseline_reporter`，导致上报器实例被赋成局部变量、模块级始终为 `None`，基线闭环在真实运行中从未触发。
- 命令监控重写：4688 事件改用 XML 解析 `Data[@Name]`（不再字符串切分）、规则外置为 `agent/rules/command_rules.yaml`（17 条，带等级与 MITRE）、取最高命中等级并按 `detector.command.min_level` 过滤、60 秒同命令去重；Linux 侧 auditd 按 a0..aN 还原命令行。
- 报警统一分级：`detector.alert.min_level` 以下的检测结果只写本地日志不推送，避免低危噪音。
- 勒索诱饵：监控目录可配（`detector.ransomware.watch_dir`，缺失时回落 `~/Documents`）、新增 `on_moved`、已存在诱饵不覆盖。
- 取证补齐两个空分支：注册表自启动（Run/RunOnce 含 WOW6432Node、Winlogon、IFEO Debugger）与 WMI 持久化订阅（`__EventFilter` + `CommandLineEventConsumer`）。
- 统一子进程输出解码（`agent/core/procutil.py`，UTF-8 → 本地代码页 → GBK 回退）：修复 `ipconfig` / `wevtutil` / `net user` 等命令在中文 Windows 上按 UTF-8 解码时后台线程抛 `UnicodeDecodeError`、整段采集结果丢失且只留一个无上下文 Traceback 的问题。
- 补传队列先清理超过 `comm.cache_days` 的陈旧事件，避免把几个月前的事件重放到服务端时间线上。

**前端**
- 基线页接真实数据：统计卡片、状态标签补 `PENDING_REVIEW` / `INACTIVE`、新增 SOFTWARE 类型、行点击联动统计与最近比对、明细对话框、批量学习、按类型渲染差异项。
- 升级页接真实接口：包列表（平台/架构/大小）、校验、灰度下发、任务列表与状态筛选、上传对话框。
- 修正基线接口路径（`/learn`、`/approve`）与升级接口参数形态。

**文档与运维**
- 新增 `docs/operations_guide.md`：项目结构、端口清单、环境依赖实测版本、基础设施启动、初始化 SQL、账号口令、构建/启停/冒烟/日志/备份恢复、常用 SQL、故障排查表与版本发布规范（取代已过期的 `docs/deployment_and_operations.md`）。

**发布包与 Agent 打包**
- 新增 `xdr-release-v2.1.0/`：`frontend/`（Vite 产物）、`backend/`（8 个 JAR + Dockerfile + compose + init-sql）、`agent/`（`xdr-agent-win.exe` + `config.yaml`）、`nginx.conf`、`deploy.sh`、`部署说明.md`。沿用 v1.0/v1.1 约定，发布目录不纳入 Git。
- 打包修复：PyInstaller 默认按 PATH 抓 OpenSSL，实际抓到 PortableGit 的 3.5.7，与 cryptography 42 冲突导致 exe 一启动就 `legacy provider 加载失败` → `ssl` 无可用加密套件、连 HTTP 都发不出。spec 改为显式绑定构建机 Python 自带的 `libssl/libcrypto`。
- 打包修复：`datas` 补上 `agent/rules/command_rules.yaml`，否则 exe 里 17 条命令规则为空。
- 打包最小化：excludes 剔除 GUI/科学计算/测试工具链（numpy、pandas、matplotlib、Qt、jupyter 等），单文件 25MB；**tkinter 必须保留**（首次注册要弹用户信息采集窗口，排掉会导致新终端采集不到使用人信息）。
- `docker-compose` 修正：发布包内 JAR 挂载改为 `./xxx.jar`（原 `../../xdr-server/.../target/` 是开发路径）；upgrade-service 增加 `XDR_UPGRADE_PATH` 与 `./upgrade-files` 卷，避免容器重建丢升级包。
- `nginx.conf` 重写：`client_max_body_size 600m`（升级包上限 512MB，默认 1MB 会 413）、放宽代理超时、补 gzip 与 SPA 回退、反代指向 `127.0.0.1:8000`。
- `xdr-agent/config.yaml` 清空 `agent_id`（原来带着测试机的 ID，复制到其他终端会互相顶替），发布包内日志级别降为 INFO。

**测试**
- `scripts/smoke_e2e.py` 扩展为 10 步 29 项：登录与鉴权、Agent 注册、心跳与资产、事件与告警、指令通道、基线闭环（导入 → 审核 → 快照 → 落库 → 统计 → 记录查询）、实时 ALERT 告警、升级包上传/校验/灰度下发，实测 **29/29 通过**。
- 真实 Agent 联跑验证：注册 → 心跳 → 采集 → 基线快照上报（177 新增 / 1 修改）→ 数据库落库 → 告警生成，全链路无异常。

## v2.0.2（2026-12-02）打通真实数据库环境、端到端冒烟全绿

**后端**
- 数据源主机与端口参数化：7 个服务统一为 `jdbc:mysql://${XDR_DB_HOST:localhost}:${XDR_DB_PORT:3306}/...`。本机 3306 被其他 MySQL 占用（口令不同）时，改 `XDR_DB_PORT` 即可指向容器实例，无需改代码。
- 修复基线偏差告警不生成：`generateBaselineAlert()` 原先读取外层事件 map，而 `totalDiff` 位于嵌套 `eventData` 中，导致 Agent 真实上报的基线事件永远不会建告警；改为读取嵌套数据并补空值判断。

**脚本与部署**
- `service-map.ps1` 增加数据库/Redis 地址解析；`start-backend.ps1` 启动前做 TCP 预检，库不可达时快速失败并给出 3307 容器方案，不再等到登录时才冒 500。
- `docker-compose.yml`：MySQL/Redis 宿主端口可配置（`XDR_DB_PORT` / `XDR_REDIS_PORT`）；容器内改为注入 `XDR_DB_HOST=xdr-mysql`，不再整条覆盖 `SPRING_DATASOURCE_URL`（会丢掉 `allowPublicKeyRetrieval`，MySQL 8 下可能连不上）；初始化只挂 `init.sql`，`remediation_init.sql` 是非幂等 `ALTER`，重复执行会让容器初始化失败。

**测试**
- 冒烟用例对齐事件契约：`BASELINE_DIFF` 需携带 `totalDiff > 0`。
- 使用容器 MySQL 8.0（3307）+ Redis 7 实测：7 个库 16 张表导入成功，8 个服务全部就绪，冒烟 **14/14 通过**。

## v2.0.1（2026-12-02）配置与端口统一、Agent 配置生效

**后端**
- 统一服务间地址为 8001–8007，修正 `BaselineServiceClient`、`ThreatServiceClient`、`AssetServiceClient`、`AssetService`、`AlertService` 中写死的 `808x` 默认值（此前服务间调用全部打到空端口）。
- 各服务 `application.yml` 新增 `xdr.services.*` 配置段，支持 `XDR_ASSET_URL` / `XDR_THREAT_URL` / `XDR_BASELINE_URL` / `XDR_POLICY_URL` 环境变量覆盖。
- 网关路由改为可配置：默认 `http://localhost:800x`，容器部署用 `XDR_*_URI` 覆盖，本地不再依赖 `auth-service` 等主机名解析。
- 数据源账号密码改为 `${SPRING_DATASOURCE_USERNAME:root}` / `${SPRING_DATASOURCE_PASSWORD:password}`，避免本机密码不同导致全线 500。
- `deploy/backend/docker-compose.yml` 补齐上述环境变量，容器内仍按服务名寻址。

**脚本**
- 新增 `scripts/service-map.ps1`，作为端口与模块清单的唯一来源。
- `start-backend.ps1` / `stop-backend.ps1` / `build-backend.ps1` 改为按脚本位置推导项目根目录（不再写死旧路径 `e:\project\xdr-test`），端口取 8000–8007，网关最后启动。
- 兼容 PowerShell 5.1：脚本使用 UTF-8 BOM；启动前清理大小写重复的代理环境变量，避免 `Start-Process` 抛“已添加项”。

**Agent**
- `config.yaml` 真正生效：采集、心跳、指令轮询、补传、深度取证周期分别读取 `collector.asset_interval`、`heartbeat.interval`、`agent.command_interval`、`comm.flush_interval`、`collector.forensic_interval`。
- `comm.retry_times`、`comm.retry_delay`、`comm.compress`、`comm.cache_days` 接入通信层；失败重试区分 4xx 与网络错误。
- 新增 `validate_config()` 启动自检：`server_url` 缺失或缺少协议头直接退出，其余问题输出告警。

**测试**
- 新增 `scripts/smoke_e2e.py`：登录 → 未授权校验 → Agent 注册 → 心跳 → 事件上报 → 告警检索 → 指令拉取与回执，失败返回非 0。
- `mvn package` 全模块通过；`JwtUtilTest`、`AuthServiceTest` 共 5 个用例通过。
- 集群实测：8 个服务全部在 8000–8007 就绪；未授权访问返回 401；Agent 注册返回 200 并签发令牌；Agent 令牌访问管理端返回 403。

## v2.0.0（2026-12-02）Agent 轻量凭证与断网续传

**后端**
- `JwtUtil` 区分 `USER` / `AGENT` / `REFRESH` 三类令牌，Agent 令牌有效期 30 天。
- 注册接口签发 `tokenType=AGENT` 的 JWT；网关白名单收敛为登录、刷新、注册三条，按路径分流 Agent-only 与管理端接口，清理并重写身份头。
- 心跳、事件改用网关注入的 `X-Agent-Id`；指令状态更新校验归属。
- 拓扑改为读取 asset-service 本地资产快照，不再调用不存在的 threat 接口。

**Agent**
- Agent 保存 JWT 到本地 `.agent_token`（不入版本库），请求自动带 Bearer，401 时限频重注册并重试一次。
- `flush_cache()` 接入调度并加互斥，支持断网补传。

**安全清理**
- 移除登录密码调试日志；`.secret` 从 Git 索引移除并忽略；`__pycache__` 停止跟踪；JWT secret 支持 `JWT_SECRET` 覆盖。
