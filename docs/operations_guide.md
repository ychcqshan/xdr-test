# XDR 平台运维部署指南

**适用版本**：v2.0.x
**更新日期**：2026-12-03
**适用对象**：部署、运维、测试人员

> 本文档取代 `docs/deployment_and_operations.md`（旧文中的“四库”、808x 端口均已过期）。
> 文中口令仅适用于**内网开发/测试环境**，正式交付前必须更换，并改为环境变量注入。

---

## 1. 项目概览

轻量化终端安全检测系统，由三段组成：

| 组件 | 代码路径 | 说明 |
|---|---|---|
| 管理后端 | `E:\project\xdr-test-workbuddy\xdr-server` | Spring Boot 3 + Spring Cloud，8 个可运行服务 |
| 管理前端 | `E:\project\xdr-test-workbuddy\xdr-frontend` | Vue 3 + TS + Vite + Element Plus |
| 终端 Agent | `E:\project\xdr-test-workbuddy\xdr-agent` | Python 单进程，采集/检测/上报 |

- 代码仓库：<https://github.com/ychcqshan/xdr-test.git>（分支 `master`）
- 架构特征：**无注册中心、无 MQ、无 Feign**，服务间用 RestTemplate 直连，网关统一鉴权。
- 每个业务服务使用独立 MySQL 库，Redis 共用。

---

## 2. 目录与关键文件

```
E:\project\xdr-test-workbuddy\
├─ xdr-server\                     后端源码（Maven 多模块）
│  ├─ common\                      公共模块：JwtUtil / ApiResponse / 全局异常
│  ├─ api-gateway\                 网关，唯一对外入口
│  ├─ auth-service\  asset-service\  baseline-service\  threat-service\
│  ├─ policy-service\  upgrade-service\  compliance-service\
│  └─ sql\init.sql                 全量建库建表脚本（7 库 16 表）
├─ xdr-frontend\                   前端源码，构建输出到 xdr-release-v1.1\frontend
├─ xdr-agent\
│  ├─ main.py                      唯一入口
│  ├─ config.yaml                  运行配置（周期、服务地址、基线开关）
│  ├─ agent\collector\             采集器
│  ├─ agent\detector\              检测器
│  ├─ agent\comm\comm_manager.py   通信与断网补传
│  └─ xdr-agent-win.spec           PyInstaller 打包配置
├─ scripts\
│  ├─ service-map.ps1              端口/模块清单唯一来源
│  ├─ build-backend.ps1            后端构建
│  ├─ start-backend.ps1            启动（含数据库预检）
│  ├─ stop-backend.ps1             停止
│  └─ smoke_e2e.py                 端到端冒烟
├─ deploy\
│  ├─ backend\docker-compose.yml   容器化编排
│  └─ frontend\nginx.conf          前端静态托管 + /api 反代
├─ logs\                           运行日志（已加入 .gitignore）
├─ CHANGELOG.md                    版本台账
└─ xdr-release-v1.1\               前端构建产物目录
```

---

## 3. 端口与服务清单

| 服务 | 模块目录 | 端口 | 是否必需 |
|---|---|---|---|
| API 网关 | `api-gateway` | **8000** | 是（唯一入口） |
| 认证服务 | `auth-service` | 8001 | 是 |
| 资产服务 | `asset-service` | 8002 | 是 |
| 基线服务 | `baseline-service` | 8003 | 建议 |
| 威胁服务 | `threat-service` | 8004 | 是 |
| 策略服务 | `policy-service` | 8005 | 建议 |
| 升级服务 | `upgrade-service` | 8006 | 建议 |
| 合规服务 | `compliance-service` | 8007 | 建议 |
| MySQL | 容器 `xdr-mysql` | 宿主机 **3307** → 3306 | 是 |
| Redis | 容器 `xdr-redis` | 6379 | 是 |
| 前端开发服务器 | vite | 5173 | 仅开发 |

> 本地开发时前端 `vite.config.ts` 已把 `/api` 代理到 `http://localhost:8000`，无需额外配置跨域。

---

## 4. 环境依赖

| 依赖 | 要求 | 本机已验证 |
|---|---|---|
| JDK | 17+ | 25.0.1 |
| Maven | 3.8+ | 3.9.12（`D:\Java\apache-maven-3.9.12`） |
| Node.js | 18+ | 22.22.2 |
| Python | 3.10+ | 3.13.14 |
| Docker Desktop | 任意近期版本 | 29.1.3 |
| MySQL | 8.0 | 容器 mysql:8.0（8.0.45） |
| Redis | 7 | 容器 redis:latest |

---

## 5. 基础设施（MySQL / Redis）

### 5.1 现状说明（重要）

本机 **3306 已被 Windows 服务 `MySQL80` 占用，且 root 口令不是 `password`**，直接连会全接口 500。
因此项目库使用容器实例，映射到 **3307**：

```powershell
# MySQL（容器名 xdr-mysql，数据卷 xdr-mysql-data）
docker start xdr-mysql
# 首次创建（若容器不存在）：
docker run -d --name xdr-mysql -p 3307:3306 `
  -e MYSQL_ROOT_PASSWORD=password `
  -v xdr-mysql-data:/var/lib/mysql mysql:8.0

# Redis（容器名 xdr-redis）
docker start xdr-redis
```

检查状态：

```powershell
docker ps --filter name=xdr- --format "{{.Names}}  {{.Status}}  {{.Ports}}"
```

### 5.2 初始化数据库

`xdr-server\sql\init.sql` 已包含全部 7 个库、16 张表及历史修复字段（`response_status` 等），**只执行这一份**。
`remediation_init.sql` 是非幂等 `ALTER`，重复执行会报错，仅作历史留档。

```powershell
docker exec -i xdr-mysql mysql -uroot -ppassword < xdr-server\sql\init.sql
```

校验：

```powershell
docker exec xdr-mysql mysql -uroot -ppassword -N -e `
  "select table_schema, count(*) from information_schema.tables where table_schema like 'xdr_%' group by table_schema;"
```

预期：`xdr_auth 1 / xdr_asset 4 / xdr_baseline 2 / xdr_threat 3 / xdr_policy 2 / xdr_upgrade 2 / xdr_compliance 2`。

### 5.3 使用原生 MySQL 的替代方式

若环境没有 Docker，改用本机 MySQL 时只需设置环境变量，无需改代码：

```powershell
$env:XDR_DB_HOST='127.0.0.1'
$env:XDR_DB_PORT='3306'
$env:SPRING_DATASOURCE_USERNAME='root'
$env:SPRING_DATASOURCE_PASSWORD='你的真实口令'
```

---

## 6. 账号与口令清单

| 用途 | 账号 | 口令 | 来源 |
|---|---|---|---|
| 平台管理员 | `admin` | `admin123` | `xdr-server\sql\init.sql`（BCrypt 种子） |
| MySQL | `root` | `password` | 容器环境变量 `MYSQL_ROOT_PASSWORD` |
| Redis | 无 | 无（未启用密码） | 容器默认 |
| JWT 签名密钥 | — | 见 `application.yml` 的 `jwt.secret` 默认值 | 可用 `JWT_SECRET` 环境变量覆盖 |

安全要求：
1. 正式环境必须更换上面全部口令，并通过环境变量注入，不要提交到仓库。
2. 修改管理员密码：登录后走平台用户管理，或重新生成 BCrypt 哈希后更新 `user_info.password`。
3. `JWT_SECRET` 必须是 Base64 编码的足够长度随机串，更换后所有已签发令牌立即失效。

---

## 7. 构建

### 7.1 后端

```powershell
cd E:\project\xdr-test-workbuddy
.\scripts\build-backend.ps1          # 等价于 mvn clean install -DskipTests
.\scripts\build-backend.ps1 -WithTests   # 含单元测试
```

构建前脚本会自动停止占用端口的服务（jar 被 java 进程占用会导致构建失败）。

### 7.2 前端

```powershell
cd E:\project\xdr-test-workbuddy\xdr-frontend
npm install
npm run build      # 输出到 ..\xdr-release-v1.1\frontend
```

开发调试：`npm run dev`（http://localhost:5173）。

### 7.3 Agent 打包

```powershell
cd E:\project\xdr-test-workbuddy\xdr-agent
pip install -r requirements.txt
python -m PyInstaller --clean xdr-agent-win.spec   # 产物在 dist\xdr-agent-win.exe
```

运行态依赖：`config.yaml`、`agent\rules\attack_features.yaml`、`agent\rules\command_rules.yaml` 必须与 exe 同目录（spec 已配置打包规则文件）。

### 7.4 源码方式跑 Agent（联调/排障）

```powershell
cd E:\project\xdr-test-workbuddy\xdr-agent
pip install -r requirements.txt

# 指向本地后端；不设置则使用 config.yaml 里的 server_url
$env:XDR_SERVER_URL='http://localhost:8000'
python main.py
```

首次启动会在同目录生成 `.agent_token`（Agent 凭证，30 天有效，勿外传）与 `cache.db`（增量状态与断网补传队列），三者均已加入 `.gitignore`。

需注意的两点：

- **4688 进程审计**：未开启「审核进程创建」策略时日志会提示 `订阅 4688 失败（拒绝访问）`，命令检测降级为不可用（其余功能正常）。开启方式：`gpedit.msc` → 计算机配置 → Windows 设置 → 安全设置 → 高级审核策略 → 详细跟踪 → 审核进程创建，或 `auditpol /set /subcategory:"进程创建" /success:enable`。
- **诱饵文件**：勒索检测会在 `detector.ransomware.watch_dir`（默认 `~/Documents`）投放隐藏文件 `.sys_cache_info`，已存在时直接复用不覆盖。

---

## 8. 启动与停止

### 8.1 一键启停（推荐）

```powershell
# 启动：先做数据库连通性预检，再按 8001-8007 → 8000 顺序拉起
$env:XDR_DB_PORT='3307'
.\scripts\start-backend.ps1

# 停止：按端口清理 java 进程
.\scripts\stop-backend.ps1
```

启动成功标志：

```
XDR 后端全部启动成功
网关地址: http://localhost:8000
```

若数据库不可达，脚本会**立即失败**并提示改用 3307，不会进入“服务起来了但全部 500”的状态。

### 8.2 单独启动某个服务（排障用）

```powershell
cd E:\project\xdr-test-workbuddy\xdr-server
java -jar .\threat-service\target\threat-service-1.0.0-SNAPSHOT.jar
```

### 8.3 容器化启动

```powershell
cd E:\project\xdr-test-workbuddy\deploy\backend
docker compose up -d
```

容器内通过 `XDR_*_URI` 使用服务名寻址；数据库注入 `XDR_DB_HOST=xdr-mysql`。

---

## 9. 验证

### 9.1 端口自检

```powershell
8000..8007 | ForEach-Object { "$_ : $(if (Get-NetTCPConnection -LocalPort $_ -State Listen -ErrorAction SilentlyContinue) {'UP'} else {'DOWN'})" }
```

### 9.2 端到端冒烟

```powershell
$env:PYTHONIOENCODING='utf-8'
python .\scripts\smoke_e2e.py --username admin --password admin123
```

覆盖：登录 → 未授权拒绝 → Agent 注册 → 心跳 → 资产注册 → 事件上报 → 告警检索 → 指令下发与回执。全通过时退出码 0。

### 9.3 关键接口手测

```powershell
# 未带凭证应返回 401
curl.exe -s -o NUL -w "%{http_code}`n" http://localhost:8000/api/v1/assets

# 登录拿 token
curl.exe -s -X POST http://localhost:8000/api/v1/auth/login `
  -H "Content-Type: application/json" `
  -d "{\"username\":\"admin\",\"password\":\"admin123\"}"
```

---

## 10. 日常运维

### 10.1 日志

| 内容 | 位置 |
|---|---|
| 各服务标准输出 | `logs\<service>.log` |
| 各服务错误输出 | `logs\<service>-error.log` |
| Agent 日志 | `xdr-agent\logs\` |

```powershell
Get-Content .\logs\threat-service.log -Tail 50 -Wait     # 实时跟随
Select-String -Path .\logs\*.log -Pattern "Exception|ERROR" | Select-Object -Last 30
```

### 10.2 进程与端口

```powershell
Get-NetTCPConnection -LocalPort 8000 -State Listen | Select-Object OwningProcess
Get-Process java | Select-Object Id, StartTime, CPU
```

### 10.3 数据备份

```powershell
# 全量备份
docker exec xdr-mysql mysqldump -uroot -ppassword --databases `
  xdr_auth xdr_asset xdr_baseline xdr_threat xdr_policy xdr_upgrade xdr_compliance `
  > backup_$(Get-Date -Format yyyyMMdd_HHmm).sql

# 恢复
Get-Content .\backup_20261203_1000.sql | docker exec -i xdr-mysql mysql -uroot -ppassword
```

### 10.4 常用数据核查 SQL

```sql
-- 在线资产
select agent_id, hostname, os_type, status, last_heartbeat from xdr_asset.asset;
-- 最近告警
select id, agent_id, level, threat_type, title, status, created_at
  from xdr_threat.alert order by created_at desc limit 20;
-- 待执行指令
select id, agent_id, command_type, status, created_at
  from xdr_policy.response_command where status='PENDING';
-- 基线状态
select agent_id, type, status, version, learning_end from xdr_baseline.baseline;
```

---

## 11. 常见故障排查

| 现象 | 原因 | 处理 |
|---|---|---|
| 登录返回 500，日志 `Access denied for user 'root'@'localhost'` | 连到了本机 3306 的 MySQL80（口令不同） | 设置 `XDR_DB_PORT=3307` 指向容器库；或改 `SPRING_DATASOURCE_PASSWORD` |
| 启动脚本报“无法连接数据库” | 容器未启动 | `docker start xdr-mysql` |
| 网关返回 503 | 网关先于业务服务启动，或服务名解析失败 | 用 `start-backend.ps1`（网关最后启动）；容器内用 `XDR_*_URI` |
| 所有接口 401 | 未带 `Authorization: Bearer`，或 JWT 密钥不一致 | 检查各服务与网关的 `jwt.secret` / `JWT_SECRET` 是否一致 |
| Agent 上报 401 | Agent 令牌过期或丢失（`.agent_token` 被删） | Agent 会自动重注册；查 `401` 后是否 60s 内重试 |
| 构建报“jar 被占用” | 服务仍在运行 | 先 `stop-backend.ps1` |
| PowerShell 中文乱码 / “字符串缺少终止符” | 脚本无 UTF-8 BOM | 以 UTF-8 with BOM 保存 |
| `Start-Process` 报“已添加项” | 环境里 `HTTP_PROXY` 与 `http_proxy` 同时存在 | 启动脚本已自动清理；手工启动时先 `Remove-Item Env:http_proxy` |
| 事件上报成功但无告警 | 事件缺 `totalDiff`（基线）或 `summary.foundAnomalies`（取证） | 按契约补齐字段；见 `AlertService.receiveEvent` |
| 前端刷新 404 | nginx 缺 history 回退 | 确认 `try_files $uri $uri/ /index.html` |

---

## 12. 版本与发布

- 版本节奏：`v2.0.x`，一次相关迭代一次提交，标题格式 `v2.0.x (YYYY-MM-DD) 中文摘要`。
- 变更记录：根目录 `CHANGELOG.md`。
- 前端产物：`xdr-release-v1.1\frontend`。
- 后端产物：各模块 `target\*-1.0.0-SNAPSHOT.jar`。
- 历史发布目录 `xdr-release-v1.0/` 等仅作留档，不要部署。
