# 更新记录

版本号规则：`v2.0.x`，每完成一个相关迭代递增一位，提交信息与本节保持一致。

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
