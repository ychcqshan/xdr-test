# v2.20.x 线上部署与上线前测试报告

| 项目 | 内容 |
|---|---|
| 报告日期 | 2026-12-27 16:07 CST |
| 被测系统 | XDR 平台（111.229.201.185，Ubuntu 24.04 / Docker 28.2.2） |
| 部署版本 | 本地 `3f74e6f`（含 v2.20.0 及之后 9 个提交） |
| 线上原基线 | `c185734` = v2.19.2 |
| 结论 | **通过**。71 条断言全部通过，另经变异验证证明断言有效。遗留 5 项非本次引入的问题，见第 7 节 |

---

## 1. 结论摘要

- 部署窗口 **15:33:20 – 15:34:20**（首条停止 15:33:22，末条启动完成 15:34:20，**停机实际 58 秒**），11 个容器全部 Up。
- 三套测试共 **71 条断言，0 失败**：

| 测试套件 | 位置 | 代码中断言点 | 实际执行断言 | 结果 |
|---|---|---|---|---|
| `online_v2200_check.py` | 服务器容器内直连业务服务 | 33 | 33 | 33 / 0 |
| `online_v2200_e2e.py` | 服务器本机走公网入口 nginx:80 | 12 | **14** | 14 / 0 |
| `online_v2200_ui.py` | 真实 Chrome 打开公网地址操作界面 | 17 | **24** | 24 / 0 |
| **合计** | | 62 | **71** | **71 / 0** |

> 「断言点」少于「实际执行断言」是因为部分断言写在循环里：e2e 的未鉴权检查对 4 个路径各跑一次（+2），UI 的汇总条检查对 6 个标签各跑一次（+5）。报告一律以**实际执行数**为准。


- 三套脚本各自做了 **变异验证**（故意改错断言期望值，确认能变红），共 10 组变异全部变红 —— 说明这 71 条不是空跑。

---

## 2. 部署前处置

### 2.1 数据备份

| 产物 | 大小 | 用途 |
|---|---|---|
| `/root/xdr/backups/schema-before-v2200.sql` | 13 KB / 8 张表 | 表结构回退 |
| `/root/xdr/backups/full-before-v2200.sql.gz` | 29 MB | 全量数据回退 |

### 2.2 补建 3 张缺失表（硬阻塞项）

线上基线缺表，且 `.gitignore:65` 的 `*.sql` 规则把迁移脚本全部忽略，导致脚本从未入库。

| 表 | 所属库 | 列数 | 线上实测 |
|---|---|---|---|
| `triage_item` | `xdr_insight` | 34 | 34 ✓ |
| `triage_feedback` | `xdr_insight` | 8 | 8 ✓ |
| `detection` | `xdr_threat` | 29 | 29 ✓ |

> 注意：`xdr-server/sql/insight-triage.sql` **缺 `USE` 语句**，直接 `mysql < 文件` 会报
> `ERROR 1046 (3D000) No database selected`，必须显式指定库名：
> `mysql -uroot -p xdr_insight < insight-triage.sql`。

### 2.3 产物上传

9 个 jar + `application.yml` + 前端包，**逐个上传并逐个核对 MD5**，本地/远端比对「一致 10 个，不一致 0 个」。单文件耗时 53–67 秒。

> 采用逐个上传而非一条 `scp` 批量：历史上有过单条命令传 250MB 跑到 90 分钟、某文件卡在 31MB/42MB 且 75 分钟零进展的僵死记录，连接僵死却不报错。逐文件 + 立即校验 MD5 能把"传坏"从"传完才发现"提前到"这一秒就发现"。

---

## 3. 部署执行

| 阶段 | 时间 |
|---|---|
| 开始部署 / 产物校验通过 | 15:33:20 |
| 首个服务停止（threat-service） | 15:33:22 |
| 全部服务停止 | 15:34:09 |
| 文件替换完成（9 jar + yml + 前端 48 文件） | 15:34:13 |
| 全部服务启动完成 | 15:34:20 |
| **停机时长（首个停止 → 全部启动）** | **58 秒** |

替换采用三条硬约束：

1. **只用 `cp -f`，绝不用 `mv`** —— jar 与 `application.yml` 都是**单文件 bind mount**（`/root/xdr/backend/xxx.jar → /app/app.jar`），`mv` 会更换 inode，容器内仍指向被删除的旧文件。
2. **先 stop 再 cp** —— JVM 懒加载 class，边写边读可能读到半截文件。
3. **`.bak-v2200` 已存在则不覆盖** —— 重复执行不会冲掉干净的回退点。

替换后逐个比对目标文件与暂存文件 MD5，防止 `cp` 被中断留下半截文件。

---

## 4. 测试结果明细

### 4.1 容器内直连检查（33/0）

在服务器上进入容器内直连业务服务，绕过网关，验业务逻辑本身。

| 分组 | 关键断言 | 结果 |
|---|---|---|
| 容器状态 | 11 个容器全部 Up、9 个业务容器在运行 | PASS |
| 代码落地 | threat 容器内 class 含 `listGroupMembers`、insight 容器内含 triage 代码 | PASS |
| 表结构 | `triage_item` 34 列 / `triage_feedback` 8 列 / `detection` 29 列 | PASS |
| 新接口直连 | `/alerts/groups/members`、`/detections`、`/notifications/unread` 均 200 | PASS |
| 网关路由 | `/detections`、`/notifications` 经网关返回 **401**（已路由）而非 **404** | PASS |
| 归并口径 | 明细 `total` == 归并 `occurrences`（实测 61 == 61） | PASS |
| 明细归属 | 明细全部属于同一归并键（agent + type + title） | PASS |
| 明细排序 | 按发现时间**倒序**：`2026-12-27T01:45:57 > 00:45:56 > 12-26T23:45:53` | PASS |
| 明细首行 | 首行 `createdAt` == 归并 `lastSeen` | PASS |
| 参数校验 | 缺归并键时返回 **HTTP 400** 拒绝，未放宽成"整台终端全部告警" | PASS |
| 分页 | 超大 `size` 不影响 `total` | PASS |
| 负向筛选 | 不存在的 IP 返回 0 条（未退化成全量） | PASS |
| 研判队列 | 接口返回 200 | PASS |
| 前端产物 | `index.html` 引用构建后 js、static 有 js 产物、产物含 `groups/members` 调用 | PASS |
| 日志 | threat / 网关**本次启动后** ERROR 数均 ≤ 3 | PASS |

> 日志统计以 `docker inspect --format '{{.State.StartedAt}}'` 为界，而非 `--since 5m`。
> 原因：刚改完配置时日志里留着修复前的错误，按时间窗统计会把"已修好的旧错误"算成"正在发生的故障"。

### 4.2 公网入口端到端（14/0）

在服务器本机走 `nginx(80) → 网关(8000) → 业务服务` 全链路。

| 断言 | 结果 |
|---|---|
| nginx 已反代到网关（错误口令返回 4xx 而非连不上） | PASS |
| 管理员登录取得访问令牌（字段：`accessToken` / `refreshToken` / `loginName` / `role` / `expiresIn`） | PASS |
| 告警列表可达且有数据 | PASS |
| 事件归并列表可达 | PASS |
| **事件明细经公网入口可取**（本次核心功能） | PASS |
| 明细 `total` == 归并 `occurrences` | PASS |
| 明细行内容属于该事件 | PASS |
| 检测发现（detections）经公网可达 | PASS |
| 通知中心（notifications）经公网可达 | PASS |
| 研判队列经公网可达 | PASS |
| 无令牌访问 `/alerts`、`/detections`、`/notifications/unread`、`/insight/triage/queue` 均 **401** | PASS ×4 |

### 4.3 真实浏览器 UI 实测（24/0）

用真实 Chrome 打开 `http://111.229.201.185`，走真实表单登录，操作真实 DOM。

**登录与进入：**
- 到达线上登录页、登录表单已填写、登录成功并拿到令牌（PASS ×3）
- SPA 路由跳转 `/alerts`、告警列表渲染出数据行（PASS ×2）
- 切到「按事件」视图，归并视图加载完成（出现次数徽标 + 19 行数据）（PASS）

**事件详情弹窗：**

实测打开的归并行：`终端入侵痕迹预警: 发现20项异常 / 入侵痕迹 / AGENT-288BD070D9120C97 / 严重`

| 汇总项 | 实测值 |
|---|---|
| 累计发生 | 13 |
| 待处理 | 13 |
| 活跃天数 | 1 |
| 最高级别 | 严重 |
| 首次出现 | 2026-12-27 03:45:54 |
| 最近出现 | 2026-12-27 15:45:56 |

- 汇总条 6 项齐全（PASS ×6）
- 明细表格渲染出数据行（PASS）
- 明细区显示「共 13 条」徽标（PASS）
- 条数与汇总一致，无不一致警告（`sum-diff` 不存在）（PASS）
- 弹窗未超出视口（PASS）
- **跨层一致性**：弹窗「累计发生 13」== 列表「出现次数 13」（PASS）
- **跨层一致性**：明细「共 13 条」== 列表「出现次数 13」（PASS）

> 后两条是本轮新增的断言。列表看 13 次、点进去看 10 行（`max-height` 滚动）、徽标写 13 条 —— 三处数字必须自洽，否则用户会以为数据错了。只看"有没有数字"是测不出这类问题的。

**其他页面：** 研判队列、总览、资产、用户管理 —— 4 页路由均真实落地且主内容有实际文本、无错误提示（PASS ×4）。

---

## 5. 断言有效性验证（变异测试）

只有能变红的断言才算断言。对三套脚本各挑了关键断言，**只改期望值、不动被测系统**，确认能报 FAIL：

| 套件 | 变异内容 | 结果 |
|---|---|---|
| check | `triage_item` 期望 34 列 → 33 列 | FAIL，`<- 34` ✓ |
| check | 明细 total == occurrences → 差 1 | FAIL，`<- 归并=61 明细total=61` ✓ |
| check | 明细倒序 → 升序 | FAIL，附时间数组 ✓ |
| check | 缺归并键要求 4xx → 要求 200 | FAIL，`<- HTTP 400` ✓ |
| e2e | 未鉴权要求 401 → 要求 200 | FAIL ×4，`<- HTTP 401` ✓ |
| e2e | 明细 total == occurrences → 不等 | FAIL，`<- 61 vs 61` ✓ |
| e2e | 取得令牌 → 要求无令牌 | FAIL ✓ |
| ui | 弹窗累计发生 `==` → `!=` | FAIL，`<- 弹窗=13 列表=13` ✓ |
| ui | 汇总条必含标签 → 换成不存在的标签 | FAIL，列出真实 6 项 ✓ |
| ui | 明细徽标含「共」→ 换不存在字符 | FAIL，`<- ['共 13 条']` ✓ |

**10 / 10 全部变红**，无一条是空断言。

---

## 6. 本次部署中修掉的关键缺陷

### 6.1 网关路由占位符退化成 localhost（最严重）

上传的 `api-gateway/application.yml` 使用 `${XDR_AUTH_URI:http://localhost:8001}` 这类占位符，注释写"容器部署时用 `XDR_*_URI` 覆盖为容器服务名"。但线上 `docker-compose` **只注入了 `XDR_INSIGHT_URI`**，其余 7 个全部退化成 `localhost`。

后果：网关容器内 `localhost:8004` 连不上 threat-service，`/events`、`/heartbeat` 等接口 **500 洪泛**。

实测：网关容器内访问 8001–8008 全部 `Connection refused`，但直连 8004 完全正常 —— 证明服务是好的，只是网关找不到它。

修法：以线上旧 yml（硬编码服务名 `http://threat-service:8004`）为基准，只补两个新路由前缀：

```bash
cp -p application.yml.bak-v2200 /tmp/gw-fixed.yml
sed -i 's#- Path=/api/v1/alerts/\*\*,/api/v1/events/\*\*#- Path=/api/v1/alerts/**,/api/v1/events/**,/api/v1/detections/**,/api/v1/notifications/**#' /tmp/gw-fixed.yml
cp -f /tmp/gw-fixed.yml application.yml && docker restart api-gateway
```

验证：`/events`、`/heartbeat` 从 **500 → 401**（说明已转发，仅缺令牌）；网关重启后 ERROR **0 条**。

> 教训：`${VAR:localhost}` 这种写法在容器编排里是陷阱 —— 缺一个环境变量不会报错，只会静默指向自己。**硬编码服务名才符合容器网络的实际语义**。

### 6.2 测试脚本自身的三个缺陷（也是本轮修的）

| 现象 | 真因 | 修法 |
|---|---|---|
| UI 登录始终失败，被当成"登录接口有问题" | 线上按钮文案是「安全**登入**系统」，脚本正则只匹配「登录」 | 正则补 `登入` |
| 重新运行 UI 脚本时所有断言莫名失败 | 上次登录残留 `accessToken`，路由守卫把 `/login` 重定向到 `/dashboard`，表单根本不存在 | 进 `/login` 前先 `localStorage.clear()` |
| e2e 突然 0/14 全挂，`HTTP 0` | 本机 shell 有 `HTTP_PROXY=http://127.0.0.1:63613`，而 `NO_PROXY` 只含 localhost，请求被发给了代理 | 脚本内清空代理变量并 `install_opener(ProxyHandler({}))` |

> 第三条尤其值得记：脚本必须自己掌握网络路径，不能取决于"跑它的人当前开了什么代理"。否则线上明明是好的，本地一开代理就报全线故障。

---

## 7. 遗留问题（均为非本次引入，建议排期）

| # | 问题 | 影响 | 建议 |
|---|---|---|---|
| 1 | `.gitignore:65` 的 `*.sql` 把迁移脚本全忽略，`insight-triage.sql`、`v2.19.0_detection.sql` 均为 untracked | **新机器装不出完整库**，本次就是因此缺 3 张表 | 改显式白名单 `!xdr-server/sql/*.sql` |
| 2 | 线上 LLM API Key 401 | AI 研判问答不可用（降级路径正常） | 更新 Key |
| 3 | `XDR_TRIAGE_ENABLED=false` | 主动研判队列不生成新条目（表为空、接口可用） | 确认后开启 |
| 4 | 8000 端口公网开放 + 注册免凭证 | 攻击面偏大 | 收端口 / 加注册校验 |
| 5 | root 口令直接写在命令里，`docker-compose` 缺 `insight-service` 定义 | 运维与一致性风险 | 改密钥文件；补齐 compose |
| 6 | 磁盘 40G 已用 35G（**91%**），可用 3.5G | 后续发布可能失败 | 清理旧 `.bak-*` 与镜像 |

> 第 6 项：本轮已清理一批临时目录（可用空间 3.6G → 3.9G，现状 3.5G）。`/root/xdr/backend/` 下仍留有 **27 个历史 `.bak-*` 文件、合计 852MB**（含 4 个版本的 api-gateway 备份）。建议保留最近 2 个版本，其余清理后约可释放 500MB 以上。


---

## 8. 回退方案

回退点齐备，均为**就地备份、未被覆盖**：

```bash
cd /root/xdr/backend
# 1) 恢复 jar（9 个）
for f in *.jar.bak-v2200; do cp -f "$f" "${f%.bak-v2200}"; done
# 2) 恢复网关配置
cp -f application.yml.bak-v2200 application.yml
# 3) 恢复前端
rm -rf /var/www/html/* && cp -a /var/www/html.bak-v2200/. /var/www/html/
# 4) 重启
docker restart api-gateway auth-service asset-service baseline-service \
  threat-service policy-service upgrade-service compliance-service insight-service
```

数据库层：3 张新表为**纯新增**，旧版本代码不读它们，无需回滚表结构；如需彻底还原，可用 `full-before-v2200.sql.gz`。

**回退耗时预估：约 3–5 分钟**（含 9 个 jar 拷贝与容器重启）。

---

## 9. 测试脚本清单

| 脚本 | 运行位置 | 说明 |
|---|---|---|
| `scripts/online_v2200_check.py` | 本机（经 SSH 在容器内执行） | 33 条，验业务逻辑 |
| `scripts/online_v2200_e2e.py` | 服务器本机 | 14 条，验 nginx→网关→服务全链路 |
| `scripts/online_v2200_ui.py` | 本机 Chrome（CDP 9555） | 24 条，验真实界面 |
| `scripts/xdr_upload.py` | 本机 | 逐文件上传 + MD5 核对 |
| `artifacts/deploy-stage/deploy_v2200.sh` | 服务器 | 停机替换 + 回退点保护 |

复跑方式：

```bash
# 断言 1/3（本机）
python scripts/online_v2200_check.py
# 断言 2/3（先上传到服务器）
python .archify/tools/remote.py "python3 /tmp/online_v2200_e2e.py"
# 断言 3/3（需 Chrome 开着 --remote-debugging-port=9555 --no-proxy-server）
python scripts/online_v2200_ui.py
```
