# v2.20.x 上线清单（本地 `94d6b9b`，线上基线 `c185734` = v2.19.2）

> 状态：**本地回归已全绿，尚未上线**。等用户授权后按本清单执行。

## 0. 一句话范围

线上落后 **9 个提交**，其中会改变线上行为的是：

| 提交 | 内容 | 后端 | 前端 | 迁移 |
|---|---|---|---|---|
| `254215b` | v2.20.0 通知中心 + 用户管理真实化 + 进程链检测 | auth, threat, gateway.yml | ✓ | `detection` 表 |
| `5de7e16` | 总览页单位排名 + 取数失败不再静默归零 | threat | ✓ | — |
| `ca2f12e` | insight 主动研判队列 | insight | ✓ | `triage_item`, `triage_feedback` |
| `f203f5a` `e7227e0` `94d6b9b` | 提示层/通知中心/查询区/事件明细 UI | — | ✓ | — |
| `79ca079` `c98c62f` `9c30346` `c117ce6` | 探针与脚本 | 不走这条路径 | — | — |

## 1. 产物（已构建、已校验）

| 文件 | md5 | 大小 |
|---|---|---|
| `threat-service-1.0.0-SNAPSHOT.jar` | `d37451e1cff83865d3d3c911b8c9157e` | 40MB |
| `insight-service-1.0.0-SNAPSHOT.jar` | `af1f30cfadd5b668e4f78ac852b9c17a` | 40MB |
| `auth-service-1.0.0-SNAPSHOT.jar` | `609f997ae7f4ab32c034ae0ea161c136` | 41MB |
| `api-gateway-1.0.0-SNAPSHOT.jar` | `a2cad1faf089756c44275635f4332074` | 41MB |
| `xdr-release-v2.20.0/frontend/` | — | 3.1MB / 46 files |

另外 5 个服务（asset / baseline / policy / upgrade / compliance）本次无代码改动，
但**全量 `mvn -o -DskipTests clean package` 后一并替换更稳**，可消除 common 版本分叉。
全量构建已验证：9 个服务的 `common` 内嵌 md5 统一为 `af5bf2516639`（无分叉）。
9 个业务 jar 合计 364MB。

> 注意：`clean package` 前必须 `stop-backend.ps1`，否则 jar 被运行中的 JVM 占用，
> `clean` 会报 `Failed to delete ...jar`（这是预期，不是缺陷）。

## 2. 上线前必须做的事（缺一项都会失败）

### 2.1 补 3 张表

```bash
# 在 xdr-mysql 容器内执行，两份脚本都验证过幂等（重复跑 rc=0）
mysql -uroot -p xdr_insight < xdr-server/sql/insight-triage.sql
mysql -uroot -p xdr_threat  < xdr-server/sql/v2.19.0_detection.sql
```

已验证：干净库从零执行 → rc=0；重复执行 → rc=0；三张表列结构与开发库 **ALL_SAME**
（triage_item 34 列 / triage_feedback 8 列 / detection 29 列）。

### 2.2 换网关 application.yml

线上 `Path` 需从
`/api/v1/alerts/**,/api/v1/events/**`
改为
`/api/v1/alerts/**,/api/v1/events/**,/api/v1/detections/**,/api/v1/notifications/**`。

网关 yml 是 **bind mount 单文件**（`/root/xdr/backend/application.yml -> /app/application.yml`），
不跟 jar 走，必须手工 `cp -f`（**绝不 `mv`**，单文件 bind mount 绑 inode）。

### 2.3 把迁移脚本纳入版本库

`.gitignore:65` 的 `*.sql` 让迁移脚本全部 untracked。建议改成显式白名单：

```gitignore
*.sql
!xdr-server/sql/*.sql
```

否则任何一台新机器都装不出完整库。这是流程级缺陷，不只是本次问题。

## 3. 执行顺序

沿用 `docs/upgrade_2026-12-24_v2.19.2.md` 的三条硬约束：
`cp -f` 不 `mv`；**先 stop 再 cp**（JVM 懒加载会读到半截 class）；留 `.bak-vNNNN` 且已有不覆盖。

1. `docker stop` 业务容器（约 60 秒停机窗口，网关最后停）
2. `cp -f` 各 jar + `application.yml` + 前端产物
3. `docker start`，等健康
4. 逐文件 `md5sum` 核对
5. 跑线上验证（见 §4）

**上传方式**：逐个文件传 + 逐文件核对 md5。单条命令传 250MB 曾僵死 75 分钟零进展。

## 4. 上线后验证判据

| 检查 | 期望 |
|---|---|
| `GET /api/v1/alerts/groups/members?...` 直连 8004 | 旧版 404 → **新版 200 + 明细** |
| `GET /api/v1/detections`（经网关 8000） | 200，不是 404（路由已放行） |
| `GET /api/v1/notifications/unread`（经网关 8000） | 200，返回 `{alertCount, detectionCount, total}` |
| `GET /api/v1/notifications`（经网关 8000） | 200，`items` 非空（派生视图：未处置高危告警 + 未研判检测发现） |
| 告警页「按事件」→「详情」 | 弹窗 6 项汇总 + 明细表首屏行 + 「共 N 条」徽标 |
| 汇总 `occurrences` 与明细 `total` | 一致（不一致时界面会显式提示） |
| 研判队列 `/insight` | 卡片渲染，主机名不是 null |
| 11 个容器 | 全 Up |

## 5. 回退

| 对象 | 回退点 |
|---|---|
| 各 jar | 同名 `.bak-v2200` |
| 网关 yml | `application.yml.bak-v2200` |
| 前端 | `/var/www/html.bak-v2200` |
| 3 张新表 | 新表无存量依赖，`DROP` 即可（`insight-service` 研判默认关闭，不影响其他功能） |

## 6. 遗留（非本次引入，但影响"正式上线"判定）

- 线上 8000 公网开放 + 注册免凭证，建议安全组收紧源 IP
- 客户端 root 口令建议改密钥登录
- compose 文件缺 `insight-service` 定义（orphan container，全量重建会丢）
- 线上 LLM API Key 401 待换（影响研判实际可用性，`XDR_TRIAGE_ENABLED` 默认 false）
- `/tmp/staging-*`、`/var/www/html.bak-*` 等临时物可清理
