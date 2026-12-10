# v2.8.0 变更说明（2026-12-11）

> 主题：智能问答可用化——双视角选型 + 对话体验重做 + 三处真实缺陷修复
> 范围：`insight-service`、前端「智能分析」页、`init.sql`、新增自测与演示脚本
> 影响面：8 个业务服务的 JAR 与 v2.7.0 完全一致，线上可只替换 `insight-service` 与前端静态资源

---

## 一、本轮解决的核心问题

v2.7.0 交付时是"能点开但不能用"：服务未常驻、消息顺序会颠倒、解绑不生效、
同一问题换角色回答没差别。v2.8.0 把这四件事全部处理掉，并补齐了演示必须有的交互。

| 问题 | 根因 | 处理 |
| --- | --- | --- |
| 页面打不开 / 提问失败 | 本地只起了 7 个服务，`asset-service`(8002) 与 `insight-service`(8008) 进程已退出 | 新增 `scripts/start-demo.ps1` 一键拉起 9 服务 + 前端并做健康检查；恢复两服务常驻 |
| 回答排在自己问题前面 | `chat_message.created_at` 是秒精度 `DATETIME`，同轮两条消息同一秒，排序退化为任意序 | 改 `DATETIME(3)`，查询再加 `role` 次序兜底 |
| 解除绑定后绑定又"复活" | `updateById` 默认跳过 null 字段，解绑只清了 `bound_type` | 解绑写空串并显式落库 |
| 点 × 解绑没反应 | chip 内 `<i>×</i>` 与 Element Plus 图标 `<i class="el-icon">` 撞选择器 | 换独立 `.chip-x`，顺带修掉图标变手型的样式 bug |
| 换视角/换角色答案几乎一样 | 角色只影响动作文案，正文与收尾段落共用一套 | 角色做意图收敛 + 视角决定收尾段落（管理口径 / 操作路径） |

---

## 二、后端（insight-service，逐文件）

### `core/AgentRole.java`
- 新增 `perspective`（`manage` / `ops`）与 `audience` 字段，构造签名随之调整
- 新增 `isManage()`；角色不再只有 id/name，而是"哪个视角给谁看"

### `core/Catalog.java`
- 角色由 4 个扩到 **5 个**：管理视角 = `overview`（运营总览专家）、`governance`（安全治理专家）；运营视角 = `threat`、`response`、`compliance`
- 新增 `rolesOf(perspective)` 与 `defaultRoleOf(perspective)`
- 每个角色的 `suggestions` 重写为视角相关的问题（管理视角问趋势/投入产出/测评，运营视角问研判/处置/偏差）

### `core/Intent.java`
- 关键词表补管理向词汇（投入、产出、预算、人力、工作量、决策、达标率、控制项…）
- 新增**上下文继承**：`detect(text, lastIntent)`，只在"没命中任何关键词 + 像追问"时继承上一轮，避免新话题被上一轮带偏
- 新增 `forRole(intent, roleId)`：同一意图在不同角色下换框架（如管理视角的"整改"不落单机条款）
- `Result` 增加 `inherited` 标记

### `core/AnswerEngine.java`
- 入口签名加 `lastIntent`；意图经过"继承 → 角色收敛"两道处理
- 正文前置**视角开场**，后置**视角收尾**：管理视角给「影响面 / 工作量 / 决策项 / 汇报口径」，运营视角给「复核入口 / 验证方式 / 注意事项」
- `Collector` 增加 `facts`，把关键数字（终端数、在线数、待处置、偏差数、合规项）传给收尾段落，避免出现"0 份却写已形成清单"这类硬伤
- 管理视角动作改为决策级（批准取证 / 批准隔离 / 按事件上报 / 生成周报 / 下发整改任务）
- 新增**追问建议** `followUps`，按视角与意图各配 3 条
- 新增问题焦点细分：合规问"能不能过测评 / 要多少人力 / 谁整改"分别落到举证材料、工时前提、归责缺口；态势问"投入产出"或"部门"时也各加一段
- 单机结论带上主机名（`zw 有 2 条严重级告警…`），避免"该终端"指代不清
- 「执行过程」小节改名「理解过程」，与可折叠的执行过程区区分开

### `dto/InsightAnswer.java`、`dto/MessageView.java`
- 增加 `perspective` 与 `followUps`；消息视图同步暴露，前端不必二次解析

### `service/ChatSessionService.java`
- `ask` 取上一轮 assistant 消息的意图作为上下文；答案 payload 增存 `perspective` 与 `followUps`
- 解绑写空串（见上）；消息查询加 `created_at ASC, role DESC` 兜底
- `toView` 从 `agentRole` 推导 `perspective`，历史消息也能正确显示视角

### `controller/InsightController.java`
- 新增 `GET /api/v1/insight/perspectives`（2 视角 + 各自角色 id）
- `/agents` 支持 `?perspective=` 过滤，返回 `perspective` 与 `audience`
- 新增 `GET /api/v1/insight/targets?keyword=`：转发资产列表，只回 `agentId / hostname / ip / os / status`，供绑定下拉搜索

### `client/InsightQueryClient.java`
- 新增 `assetOptions(keyword, size)`
- 基线摘要不再输出空的"基线版本"；合规摘要如实反映"既非 PASS 也非 FAIL（检查中）"的记录

### `sql/init.sql`
- `chat_message.created_at / updated_at`、`chat_session.last_active_at` 改 `DATETIME(3)`
- 补两条幂等 `ALTER TABLE` 注释说明，供存量库升级

---

## 三、前端（xdr-frontend）

### `src/api/insight.ts`
- 新增 `perspective` / `followUps` 字段类型；新增 `getPerspectives()`、`getTargets()`；`getAgents(perspective?)`

### `src/views/insight/InsightView.vue`（重写）
- 右栏新增**视角切换**（管理 / 运营）+ 角色卡片 + 角色边界说明（给谁看 / 回答什么 / 不回答）
- 会话项：视角色点、悬停显示**重命名**与删除
- 回答卡：角色头像、置信度、意图、耗时、**复制**；阅读顺序调整为 结论 → 正文 → 依据 → 动作 → 执行过程 → **追问建议**
- 正文渲染补有序/无序列表与行内代码（仍不走 HTML 透传，先转义）
- 发送改为乐观渲染：先把自己的问题放到对话里，再显示"已用时 Ns"的等待卡；失败给可重试的错误卡，问题不会丢
- 关联对象改为**远程搜索下拉**（主机名/IP），默认选中"终端"；chip 用独立 `.chip-x` 解除绑定
- 布局：页面高度改 `100%`（原 `calc(100vh - 64px)` 会多出 1px 导致外层滚动条），输入框自适应 1–6 行，新增"回到最新"浮标、消息时间分隔、视角感知的占位文案
- Skill 区默认折叠，只显示"7/7 启用 · 只读"

---

## 四、脚本与文档（新增）

| 文件 | 用途 |
| --- | --- |
| `scripts/start-demo.ps1` | 一键拉起容器 + 后端 9 服务 + 前端，末尾做端口与登录健康检查 |
| `scripts/insight_smoke.py` | 接口层 48 项断言，覆盖视角目录、会话 CRUD、5 角色提问、多轮继承、绑定取数、越权与无头访问 |
| `scripts/cdp.py` | 极简 CDP 客户端（evaluate / click / screenshot），不依赖 playwright |
| `scripts/ui_test.py` | 页面层 45 项断言，真实 Chrome + CDP，含布局体检与控制台错误检查 |
| `docs/demo_guide_v2.8.0.md` | 8 分钟演示脚本，含话术、预期输出与现场兜底 |
| `docs/release_notes_v2.8.0.md` | 本文件 |

---

## 五、验证结果

- 接口 48/48（`scripts/insight_smoke.py`）：管理视角单轮 265ms，绑定终端单轮 195ms
- 页面 45/45（`scripts/ui_test.py`，1440×900）：视角切换、欢迎态、四段渲染（含列表）、追问、输入发送、绑定/解绑、重命名、删除、布局体检、无 JS 报错
- 分辨率 1280×720 / 1440×900 / 1920×1080：页面高度贴合视口，无横向溢出
- 构建：`npm run build`（含 `vue-tsc`）通过，产物写入 `xdr-release-v2.8.0/frontend`

---

## 六、部署注意

1. **必须执行** `init.sql` 中 `xdr_insight` 段的三条 `ALTER TABLE`（时间精度），否则历史消息顺序仍可能错乱
2. 无新增库表、无新增端口；网关 `XDR_INSIGHT_URI` 与路由沿用 v2.7.0
3. 可只替换 `insight-service-1.0.0-SNAPSHOT.jar` 与前端 `static/`；其余 8 个 JAR 与 v2.7.0 一致
4. 前端静态资源目录仍是 `static`（避开 `/assets` 路由撞名），nginx 无需特殊规则
