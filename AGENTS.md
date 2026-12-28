# AGENTS.md — XDR 平台开发路标

> 本文件是 AI 协作的**唯一入口**。只写"去哪查"和"不许做什么"，不写教程。
> 详细知识在 `.workbuddy/memory/MEMORY.md`（90+ 条真坑，按日归档 + 主索引），本文不复制。
>
> **行数上限 140 行。** 博主那套是 21 行，但他的项目单一技术栈；这里有 Java/Vue/Python/Go
> 四套栈 + 线上运维，压到 21 行只能靠省略事实，反而更危险。上限的作用是逼自己删冗余，
> 不是比谁短——**超了就把瞬态信息搬进 MEMORY.md**（数据量、当前版本这类一周后就过期的东西
> 本来就不该放在路标里）。

## 项目是什么

云-管-端 XDR 平台。三个子系统，各自技术栈独立：

| 目录 | 内容 | 技术栈 |
|---|---|---|
| `xdr-server/` | 后端 9 个微服务 | Spring Boot 3.2.3 / Java 17 / MyBatis-Plus 3.5.5 |
| `xdr-frontend/` | 前端控制台 | Vue 3 + TS + Vite + Element Plus + Pinia |
| `xdr-agent/` | Windows 探针 | Python 3.8+（打包 exe） |
| `xdr-agent-go/` | Linux/麒麟探针 | Go，静态 ELF，三架构（amd64/arm64/loong64） |

## 服务端口（唯一权威表，改端口必须同步这里）

| 模块 | 端口 | 职责 | 有测试 |
|---|---|---|---|
| `api-gateway` | 8000 | JWT 鉴权 + 路由（不连库） | ❌ |
| `auth-service` | 8001 | 用户 / JWT 签发 | ✅ 1 |
| `asset-service` | 8002 | 资产 + `host_asset_record` | ❌ |
| `baseline-service` | 8003 | 基线 | ❌ |
| `threat-service` | 8004 | 威胁 / 告警（资产同步已迁走） | ❌ |
| `policy-service` | 8005 | 策略下发 | ❌ |
| `upgrade-service` | 8006 | OTA 升级 + 探针包分发 | ❌ |
| `compliance-service` | 8007 | 合规审查 | ❌ |
| `insight-service` | 8008 | 智能研判 / 分诊 | ✅ 3 |

基础设施本地用容器：`xdr-mysql`(3307)、`xdr-redis`(6379)。**别连 Windows 本机 MySQL80 的 3306。**

## 本地验证命令（这些是唯一可信的验收方式）

```bash
# 后端：单模块编译（比全量快，错误更集中）
cd xdr-server && mvn -pl <module> -am compile -o

# 后端：跑测试（仅 auth/common/insight 有）
cd xdr-server && mvn -pl common test -o

# 前端：类型检查 —— 必须用 -b，见下方坑 1
cd xdr-frontend && npx vue-tsc -b && npm run build

# Go 探针：本机是 Windows 编不过，只能交叉验证
cd xdr-agent-go && GOOS=linux GOARCH=amd64 go vet ./...

# 探针打包（会强制校验版本号与静态链接，别绕过）
python xdr-agent-go/build_release.py

# 静态守卫（不需要服务在线，最快的一道闸，45 个脚本里最该跑的）
python scripts/mapper_guard_test.py

# 端到端（需要服务在线 + 令牌）
python scripts/smoke_e2e.py
python scripts/web_e2e.mjs

# 线上执行（需 sudo）
python .archify/tools/remote.py -s "命令"
```

**测试资产分布**（别只看 `mvn test` 就以为没测试）：

| 位置 | 数量 | 形态 | 能否自动跑 |
|---|---|---|---|
| `scripts/*.py` | 45 | 独立脚本，直连真实服务 | 需服务在线；静态类可离线 |
| `scripts/*.java` | 12 | 单文件反射测试（如 `GatewayAuthzCheck` 直测 `JwtAuthFilter`） | ⚠️ 必须带 classpath，见下 |
| `xdr-server/**/*Test.java` | 6 | JUnit | ✅ `mvn test` |
| `xdr-agent-go/*_test.go` | 8 | Go test | ❌ 本机 Windows 编译失败，需 Linux |
| `xdr-agent/` 内 | **0** | —— | 探针无单测 |
| `xdr-frontend/` 内 | **0** | —— | 前端无测试，`package.json` 无 test 脚本 |

**判断"改这块敢不敢自合"就看这张表。** 真正零测试的是 `asset-service`、`threat-service`、
`policy-service`、`frontend`——改这四个地方的逻辑，没有自动化能兜住你。
`gateway` 不算零测试：`scripts/GatewayAuthzCheck.java` 用反射直测 `JwtAuthFilter` 的白名单逻辑。

跑 `scripts/` 下脚本前先装依赖：`pip install requests`（多数脚本用它发 HTTP）。
缺依赖时脚本打印 `[X] 缺少 requests 依赖` 并退出——**那是环境问题，不是代码坏了。**
`web_e2e.mjs` 走 CDP（Chrome 需 `--remote-debugging-port=9555 --headless=new --no-proxy-server`）。

`scripts/*.java` 的正确跑法（裸 `java xxx.java` 会报 `程序包 com.xdr.common 不存在`）：
先 `cd xdr-server && mvn -q -pl common dependency:build-classpath -Dmdep.outputFile=cp.txt -o`，
再 `java -cp "$(cygpath -w "$PWD/xdr-server/common/target/classes");$(cat xdr-server/cp.txt)" scripts/Xxx.java`。

## 三个会让人白干一天的坑

**1. `vue-tsc --noEmit` 在本项目是空跑。** 根 `tsconfig.json` 是 `files: []` + `references`，
裸调什么文件都不检查。已用变异测试确证：写 `const base: number = window.location.origin`
这种明显错误，裸 `--noEmit` 返回 0、`-b` 返回 2。**只有 `-b` 或 `-p tsconfig.app.json` 才作数。**

**2. `mvn package` 不会覆盖被占用的 jar。** 服务在跑时 `target/*.jar` 时间戳不变、插件静默跳过，
测的还是旧代码。先 `scripts/stop-backend.ps1` 再 `clean package`。

**3. Git Bash 的 `/tmp` 是虚拟路径。** `javac -d /tmp/x` 写得进去、`java -cp /tmp/x` 会
`ClassNotFoundException`。在工作区内建目录（如 `artifacts/`）再编译运行。

## 不可逆操作：必须人工确认，不许 AI 自行执行

| 操作 | 为什么 |
|---|---|
| 线上 `DELETE` / `OPTIMIZE` / 删字段 | 不可恢复。本次清理删了 43 万行 |
| 替换线上 jar | 单文件 bind mount **必须 `cp -f`**；`mv` 换 inode，容器仍指旧文件 |
| `docker-compose up -d` | 见下方陷阱，会删掉 insight-service |
| 改 `jwt.exclude-paths` | 改错 → 全站 401 或裸奔 |
| 发布探针包 | 装上去就是全量终端 |
| `git push` | 先本地全绿 |

## 线上结构陷阱（111.229.201.185）

**`docker-compose.yml` 里没有 `insight-service`（实测 0 处匹配），但它正在运行且带
compose 标签。** 执行 `docker-compose up -d --remove-orphans` 会把 8008 当孤儿删掉。

其他偏差：mysql 容器建于 12-06、compose 改于 12-20（**运行态比配置旧**，重新 up 会重建容器）；
`binlog_expire_logs_seconds` 只改了运行时，容器重启回到 30 天。

## 数据量（会过期，详见 MEMORY.md「资产表数据量与大表治理」）

`host_asset_record` 约 70 万行 / 781MB，TRAFFIC 占 83% 且全来自单台探针（服务器自己）。
改 TRAFFIC/DNS 采集或清理逻辑前，**必须先读那一节**——指纹带 timestamp 是有意设计，
70% 是 count≤5 短会话而端口扫描也长这样，盲目过滤会漏检测。

## 文档位置

- **架构路标**：`AGENTS.md`（本文件）——端口、验证命令、不可逆操作
- **避坑记录**：`.workbuddy/memory/MEMORY.md` 与各日 `YYYY-MM-DD.md`（**最新**，权威来源）
- 版本与发布：`CHANGELOG.md`（184KB，**别整篇读**，用 grep 查版本号）
- 部署说明：`docs/部署说明_物理隔离环境_v2.20.md`
- 代码规范细则：`.agents/rules/`

**两份已废弃文档，别读也别往里写**：`gemini.md`（已删，描述旧副本 `e:\project\xdr-test`，
端口/容器名/服务数/白名单全错）、`.context/memories.md`（停在 2026-12-02；其独有的 9 条经验
已于 2026-12-28 迁入 `MEMORY.md`，原文保留仅作追溯）。
判断标准：**一个月没更新的文档不能当事实用**，用之前先看 `ls -la` 的修改时间。
