# XDR 平台本地启动与测试说明

**适用版本**：v2.2.1　**更新日期**：2026-12-04　**适用场景**：单机开发自测（Windows）

本文覆盖「基础设施 → 后端 → 前端 → 终端 Agent → 验证」的完整本地链路，命令可直接复制执行。

---

## 1. 环境与端口

### 1.1 前置条件

| 组件 | 版本要求 | 用途 | 校验命令 |
|---|---|---|---|
| JDK | 17 | 运行后端 | `java -version` |
| Maven | 3.8+ | 构建后端 | `mvn -v` |
| Node.js | 18+ | 前端 | `node -v` |
| Docker Desktop | 任意较新版本 | MySQL / Redis | `docker ps` |
| Python | 3.10+，装 `requests` | 冒烟测试、源码跑 Agent | `python -c "import requests"` |

> Agent 若只用打包好的 exe 运行，不需要 Python 环境。

### 1.2 端口清单（唯一来源：`scripts/service-map.ps1`）

| 端口 | 服务 | 说明 |
|---|---|---|
| 5173 | 前端 Vite Dev | 仅监听 IPv6，访问用 `localhost` |
| 8000 | api-gateway | **Agent 与前端统一入口** |
| 8001 | auth-service | 登录、用户、Agent 注册换 JWT |
| 8002 | asset-service | 资产台账、心跳、导出 |
| 8003 | baseline-service | 基线比对、偏差 |
| 8004 | threat-service | 告警、事件 |
| 8005 | policy-service | 策略下发 |
| 8006 | upgrade-service | 升级包、探针下载 |
| 8007 | compliance-service | 合规检查结果 |
| 3307 | MySQL 容器 `xdr-mysql` | **不是本机 3306** |
| 6379 | Redis 容器 `xdr-redis` | |

---

## 2. 第一步：启动基础设施

本机 3306 常被 Windows 服务 `MySQL80` 占用，且 root 口令与项目不一致，**必须用容器实例 3307**，否则后端会全接口 500。

```powershell
# 已存在容器，直接启动
docker start xdr-mysql xdr-redis

# 首次创建（容器不存在时）
docker run -d --name xdr-mysql -p 3307:3306 `
  -e MYSQL_ROOT_PASSWORD=password `
  -v xdr-mysql-data:/var/lib/mysql mysql:8.0

docker run -d --name xdr-redis -p 6379:6379 redis:latest
```

确认：

```powershell
docker ps --filter "name=xdr-" --format "table {{.Names}}\t{{.Ports}}\t{{.Status}}"
```

期望看到 `xdr-mysql` 映射 `0.0.0.0:3307->3306`、`xdr-redis` 映射 `6379`。

---

## 3. 第二步：启动后端

### 3.1 首次构建

```powershell
cd E:\project\xdr-test-workbuddy
.\scripts\build-backend.ps1
```

等价于 `mvn clean install -DskipTests`。构建前若报「文件被占用」，先执行 `.\scripts\stop-backend.ps1` 停掉旧进程。

### 3.2 启动

```powershell
.\scripts\start-local.ps1
```

`start-local.ps1` 只是把数据库端口默认成 3307，然后调用 `start-backend.ps1`：先启 7 个业务服务，最后启网关，每个服务轮询端口直到就绪（单服务最长等 60 秒）。

**启动方式很关键**：脚本用 `Start-Process` 拉起 java 子进程，这些子进程与当前 PowerShell 会话同属一个作业——会话被关掉，java 进程会被连带回收。因此：

- ✅ 在**独立 PowerShell 窗口**里执行，执行完保持窗口别关；
- ✅ 或用后台任务托管并在脚本后追加 `Start-Sleep` 保持父会话存活；
- ❌ 不要扔进那种「命令一结束就回收」的临时会话里跑，否则端口会莫名全部消失。

### 3.3 就绪判据

```powershell
8000..8007 | ForEach-Object {
  $ok = (Test-NetConnection 127.0.0.1 -Port $_ -WarningAction SilentlyContinue).TcpTestSucceeded
  "{0} -> {1}" -f $_, $(if ($ok) {'UP'} else {'DOWN'})
}
```

- 全新启动约需 **45–110 秒** 8 个端口才齐；
- 端口监听即为就绪，首次启动比后续慢（要建表、加载规则）。

### 3.4 日志

运行日志在项目根 `logs\`，每个服务两个文件：

```
logs\api-gateway.log        标准输出
logs\api-gateway-error.log  错误输出
logs\asset-service.log      ...
```

排障时优先看 `*-error.log`，业务异常基本都在里面。

---

## 4. 第三步：启动前端

```powershell
cd E:\project\xdr-test-workbuddy\xdr-frontend
npm install        # 首次或依赖变更时
npm run dev
```

访问 **http://localhost:5173**（管理员默认 `admin` / `admin123`）。

> ⚠️ Vite 只监听 IPv6 的 `[::1]:5173`，用 `http://127.0.0.1:5173` 访问会连不上，必须用 `localhost`。用 `curl http://localhost:5173` 返回 200 即正常。

前端 `/api` 由 Vite 代理到 `http://localhost:8000`，因此**后端必须先起来**，否则页面全是网络错误。

---

## 5. 第四步：接入终端 Agent

### 5.1 配置

Agent 与 `config.yaml` 必须放在同一目录（exe 读同级配置，并会回写 `agent_id`）：

```yaml
agent:
  agent_id: ""                        # 留空，首次启动自动注册并回写
  server_url: "http://127.0.0.1:8000" # 本地测试指向网关；装到终端时改成服务端地址
comm:
  trust_env: false                    # 默认直连，不沿用系统代理
  proxy: ''                           # 确需走代理再填，例如 http://127.0.0.1:7897
  timeout: 15
```

### 5.2 运行方式

**方式一：exe（推荐）**

```
xdr-agent\dist\xdr-agent-win.exe          构建产物，后端探针下载接口从这里取
xdr-release-v2.2.1\agent\xdr-agent-win.exe 发布包副本
```

双击即可。首次运行会弹「用户信息采集」窗口（使用人 / 部门 / 责任人，用于资产台账归属），填完保存后开始上报，之后不再弹。

**方式二：源码**

```powershell
cd E:\project\xdr-test-workbuddy\xdr-agent
$env:XDR_SERVER_URL = "http://127.0.0.1:8000"   # 临时覆盖配置里的 server_url
python main.py
```

源码方式需要 `apscheduler`、`watchdog`、`scapy`、`cryptography` 等依赖。

### 5.3 启动日志判据

正常启动应依次看到：

```
检测到系统代理 http://...，Agent 管控流量改为直连 http://127.0.0.1:8000
Agent 注册成功，凭证已保存: AGENT-XXXXXXXX
已应用服务端策略: 终端安全默认策略 v3
心跳上报成功: AGENT-XXXXXXXX
[PROCESS] 首次上报，执行 FULL 模式, 项数: 4xx
```

日志位置：Agent 同级的 `logs\agent.log`，本地缓存库 `cache.db`。

### 5.4 两个必须注意的点

1. **同一份 `config.yaml` 不要复制到多台终端**：`agent_id` 会被回写，带 ID 的配置拷到其他机器会互相顶替。分发前确认 `agent_id: ""`。
2. **终端装了 Clash 等代理软件不影响上报**（v2.2.1 起管控流量默认直连）。若日志出现 `127.0.0.1:7897 Read timed out`，说明用的是旧版 exe，替换为新版即可。

---

## 6. 验证清单

### 6.1 冒烟回归（首选）

```powershell
cd E:\project\xdr-test-workbuddy
$env:XDR_BASE_URL = "http://127.0.0.1:8000"
$env:XDR_USER = "admin"
$env:XDR_PASSWORD = "admin123"
python scripts\smoke_e2e.py
```

覆盖登录、鉴权、Agent 注册、心跳、事件、告警、指令、基线闭环、实时检测、升级包十条链路。**期望末行 `通过 29/29`，退出码 0。**

> 冒烟会写入测试数据（含一个测试 Agent 与升级包记录），仅用于本地/测试环境，不要对生产库执行。

> 若 `python` 提示 `缺少 requests 依赖`，换成已装依赖的解释器执行，例如
> `& "D:\programs\anaconda3\python.exe" scripts\smoke_e2e.py`。

### 6.2 页面巡检

| 页面 | 检查点 |
|---|---|
| 概览 | 统计卡有数字，趋势图/等级分布图有数据（非 0 平线） |
| 资产 | 卡片视图与列表视图都能切换；卡片显示健康分进度条；点进详情能看到「资产画像」六项指标 |
| 资产 | 「导出台账」能下载 CSV，Excel 打开中文不乱码 |
| 告警 | 列表有数据，按等级筛选有效 |
| 基线 | 列表分页可翻页，偏差数非恒 0 |
| 策略 | 改动后保存，版本号递增（v1 → v2） |
| 合规 | 选择资产后能看到检查项与得分，可导出报告 |
| 升级 | 能上传升级包、校验哈希、创建灰度任务 |
| 下载 | 点「下载探针」能拿到约 25 MB 的 exe |
| 用户 | 列表来自真实数据库，角色筛选有效 |

### 6.3 接口级抽查

```powershell
# 未授权应被网关拒绝（401）
curl.exe -s -o NUL -w "%{http_code}`n" http://127.0.0.1:8000/api/v1/assets
```

其余需要令牌的接口建议直接用冒烟脚本覆盖，手工拼 Bearer 头容易漏字段。

---

## 7. 停止与重置

```powershell
.\scripts\stop-backend.ps1    # 按 8000-8007 端口精确定位并结束进程
.\scripts\stop-agent.ps1      # 停掉本机 Agent 进程
docker stop xdr-mysql xdr-redis
```

清空资产数据（联调前重置现场）：

```powershell
# 见 scripts/clear_asset_data.sql，按注释逐表清理，注意会连带删掉关联告警与基线偏差
```

---

## 8. 常见问题

| 现象 | 原因 | 处理 |
|---|---|---|
| 后端启动即退，日志满屏 `MyBatisSystemException` / `Access denied` | 连到了本机 3306 的 MySQL80（口令不同） | 确认 `XDR_DB_PORT=3307`，或直接用 `start-local.ps1` |
| 所有接口 500，日志提示 `Table 'xxx' doesn't exist` | 库为空或未执行建表脚本 | 用 `xdr-server/sql/init.sql` 初始化对应库 |
| 启动脚本报「无法连接数据库」 | 容器没起 | `docker start xdr-mysql` |
| 脚本跑完 8 个端口全消失 | 父会话结束带走了 java 子进程 | 见 3.2，改在独立窗口/后台任务里跑并保持存活 |
| 前端 5173 打不开 | 用了 `127.0.0.1` | 改用 `localhost` |
| 前端页面全报网络错误 | 后端未就绪，或网关没起 | 先确认 8000 有监听 |
| Agent 日志 `127.0.0.1:7897 Read timed out` | 旧版 exe 沿用了系统代理 | 换 v2.2.1 及以上 exe |
| Agent 一直 401 | 令牌过期或服务端库被重置 | 删掉 `.agent_token` 重启，会重新注册 |
| Agent 上报了但页面没数据 | 设备归到了别的分组/关键字被筛掉 | 清空页面筛选条件再查 |
| `keytool`/Maven 报 JDK 版本不符 | 默认 JDK 不是 17 | 检查 `JAVA_HOME` |
| PowerShell 报「字符串缺少终止符」 | 脚本被存成 GBK | 脚本必须带 UTF-8 BOM |

---

## 9. 命令速查

```powershell
# 基础设施
docker start xdr-mysql xdr-redis
docker ps --filter "name=xdr-"

# 后端
.\scripts\build-backend.ps1          # 构建
.\scripts\start-local.ps1            # 启动（独立窗口，保持存活）
.\scripts\stop-backend.ps1           # 停止

# 前端
cd xdr-frontend; npm run dev         # http://localhost:5173

# Agent
cd xdr-agent; python main.py         # 源码
.\dist\xdr-agent-win.exe             # exe

# 验证
python scripts\smoke_e2e.py          # 期望 29/29
```
