# 变更说明 · v2.2.1 – v2.2.3

| 项目 | 内容 |
| --- | --- |
| 产品 | XDR 轻量化终端安全检测系统 |
| 版本区间 | v2.2.1 → v2.2.3（基线 v2.2.0） |
| 时间窗 | 2026-12-03 20:00 – 2026-12-04 18:50 |
| 代码提交 | `7f0ca1a`（v2.2.1 + v2.2.2）、`b1383bc`（v2.2.3）、`60f21fc`（v2.2.3 发布目录） |
| 变更规模 | 25 个文件，+949 / −112 |
| 变更性质 | Agent 通信修复、前端显示缺陷修复、全局样式底座补齐、数据库字符集修复 |

本说明覆盖本轮全部三次迭代。v2.2.1 与 v2.2.2 同在提交 `7f0ca1a`（Agent 修复与页面巡检同批提交），v2.2.3 为提交 `b1383bc` + `60f21fc`。

---

## 一、变更目的

本轮起因是打包后的 Agent 在本地运行时报 `127.0.0.1:7897 Read timed out`，随后对本地环境做端到端验收时，又暴露出一批前端显示错乱。归纳为四个问题域：

1. **Agent 流量被系统代理劫持** —— 终端装 Clash 一类代理软件时，管控流量被转进本地代理，注册、上报全部超时。
2. **前端全站样式底座缺失** —— 全局按钮规则过度覆盖、间距工具类无定义、若干骨架类从未实现，导致多页面同时出现挤压与重叠。
3. **个别页面布局错误** —— 合规建议页统计卡塌陷、远程升级页两栏过窄导致表格重叠。
4. **中文数据双重编码** —— 用户表真实姓名显示为乱码，根因在建库脚本。

---

## 二、变更文件总表

### 2.1 Agent 端（3 个文件）

| 文件 | 类型 | 版本 | 变更摘要 |
| --- | --- | --- | --- |
| `xdr-agent/agent/comm/comm_manager.py` | 修改 | v2.2.1 | 新增代理策略控制，管控流量默认直连；超时可配置；版本号升至 2.2.1 |
| `xdr-agent/agent/core/config.py` | 修改 | v2.2.1 | 新增 `comm.timeout` / `comm.trust_env` / `comm.proxy` 三项默认值 |
| `xdr-agent/config.yaml` | 修改 | v2.2.1 | `server_url` 指向本地服务；新增 `comm` 段代理与超时配置及注释 |

### 2.2 前端（11 个文件）

| 文件 | 类型 | 版本 | 变更摘要 |
| --- | --- | --- | --- |
| `xdr-frontend/src/style.css` | 修改 | v2.2.3 | 按钮选择器排除文字按钮；补齐间距工具类与 8 组骨架类（+207 行） |
| `xdr-frontend/src/views/compliance/ComplianceView.vue` | 修改 | v2.2.3 | 三张统计卡重构；仪表盘中心值自绘；一键加固白字；跳转资产台账（+250 行） |
| `xdr-frontend/src/views/upgrade/UpgradeView.vue` | 修改 | v2.2.3 | 两栏改纵向堆叠；列宽重分配；变更说明两行省略；时间格式统一 |
| `xdr-frontend/src/views/baseline/BaselineListView.vue` | 修改 | v2.2.3 | 新增 `formatTime`；统计卡文本溢出省略 |
| `xdr-frontend/src/views/policy/PolicyView.vue` | 修改 | v2.2.3 | 头部改为 flex 布局并允许换行，版本号不再被按钮压住 |
| `xdr-frontend/src/views/user/UserView.vue` | 修改 | v2.2.3 | 选择器宽度设到组件自身，修复下拉塌陷 |
| `xdr-frontend/src/stores/auth.ts` | 修改 | v2.2.2 | 用户名字段多级兜底，过滤历史脏值 |
| `xdr-frontend/src/views/asset/AssetListView.vue` | 修改 | v2.2.2 | 心跳时间改用 dayjs 格式化 |
| `xdr-frontend/src/views/dashboard/DashboardView.vue` | 修改 | v2.2.2 | 删除写死的环比百分比 |
| `xdr-frontend/src/views/download/DownloadView.vue` | 修改 | v2.2.2 | 探针版本号改为变量 |
| `xdr-frontend/vite.config.ts` | 修改 | v2.2.3 | 构建产物输出目录指向 `xdr-release-v2.2.3` |

### 2.3 后端（8 个文件）

| 文件 | 类型 | 版本 | 变更摘要 |
| --- | --- | --- | --- |
| `xdr-server/sql/init.sql` | 修改 | v2.2.3 | 首行补 `SET NAMES utf8mb4`，消除中文二次编码 |
| `xdr-server/asset-service/.../application.yml` | 修改 | v2.2.3 | JDBC `characterEncoding` 统一为 `UTF-8` |
| `xdr-server/auth-service/.../application.yml` | 修改 | v2.2.3 | 同上 |
| `xdr-server/baseline-service/.../application.yml` | 修改 | v2.2.3 | 同上 |
| `xdr-server/compliance-service/.../application.yml` | 修改 | v2.2.3 | 同上 |
| `xdr-server/policy-service/.../application.yml` | 修改 | v2.2.3 | 同上 |
| `xdr-server/threat-service/.../application.yml` | 修改 | v2.2.3 | 同上 |
| `xdr-server/upgrade-service/.../application.yml` | 修改 | v2.2.3 | 同上 |

### 2.4 配置与文档（3 个文件）

| 文件 | 类型 | 版本 | 变更摘要 |
| --- | --- | --- | --- |
| `.gitignore` | 修改 | v2.2.2 / v2.2.3 | 逐版本登记发布目录，最新为 `xdr-release-v2.2.3/` |
| `CHANGELOG.md` | 修改 | v2.2.1–v2.2.3 | 新增三节更新记录（+82 行） |
| `docs/local_test_guide.md` | 新增 | v2.2.2 | 本地服务启动测试手册，共 9 章 |

---

## 三、逐文件说明

### 3.1 Agent 端

#### `xdr-agent/agent/comm/comm_manager.py`

**问题**：`requests.Session()` 默认 `trust_env=True`，会读取 `HTTP_PROXY` / `HTTPS_PROXY` 环境变量与 Windows 注册表代理设置。终端安装 Clash / Mihomo 后（本地端口 7897），Agent 的注册、心跳、事件上报全部被转进本地代理，表现为"连接能建立、响应拿不到"的读超时，事件只能在 `cache.db` 里反复重试。

**改动**：

```python
self.timeout = get_int('comm.timeout', minimum=1)
self.session = requests.Session()
trust_env = get_bool('comm.trust_env')
proxy = get_value('comm.proxy')
if proxy:
    self.session.proxies.update({'http': proxy, 'https': proxy})
    self.session.trust_env = False
elif not trust_env:
    self.session.trust_env = False  # 管控流量默认直连
```

- 三处硬编码 `timeout=10` 全部替换为 `timeout=self.timeout`，`_request` 的默认值同步改为 `self.timeout`。
- 启动时打印实际处置方式：检测到系统代理会提示"管控流量改为直连"，现场排障不必再猜。
- `AGENT_VERSION` 由 `2.1.0` 改为 `2.2.1`，服务端资产详情不再显示落后版本。

#### `xdr-agent/agent/core/config.py`

`DEFAULTS` 新增三项，保证旧配置缺字段时也能正常启动：

```python
'comm.timeout': 15,
'comm.trust_env': False,
'comm.proxy': '',
```

#### `xdr-agent/config.yaml`

- `server_url` 由公网地址改为 `http://127.0.0.1:8000`，用于本地联调。
- `comm` 段新增 `timeout: 15`、`trust_env: false`、`proxy: ''`，并附使用说明：需要经代理访问服务端时填 `http://127.0.0.1:7897`；配置后 `trust_env` 自动失效。

### 3.2 前端

#### `xdr-frontend/src/style.css`（本轮最关键的单文件）

这是合规页、升级页"错乱"的共同根因所在。

**根因一：主按钮规则未排除文字按钮**

```css
/* 修改前 */
.el-button--primary {
  padding: 12px 28px !important;
  border-radius: 14px !important;
  box-shadow: 0 8px 20px rgba(79, 70, 229, .28);
}
```

表格里的 `<el-button link type="primary">`（一键加固、校验、灰度下发）同样带 `el-button--primary`，被撑成 12×28 的大号紫块，顶破列宽并盖住相邻单元格，视觉上就是"列标题重叠、文字压在一起"。

```css
/* 修改后 */
.el-button--primary:not(.is-link):not(.is-text) { ... }
.el-button--primary:not(.is-link):not(.is-text):not(.el-button--small) { ... }
.el-button--primary.el-button--small:not(.is-link):not(.is-text) { padding: 6px 14px; }
.el-table .el-button.is-link,
.el-table .el-button.is-text { padding: 0; box-shadow: none; background: transparent; }
```

**根因二：间距工具类全是死类**

`mb-10`（14 处）、`mr-2`（8 处）、`mt-1`（8 处）等 class 在各页面模板里大量使用，但全站没有一处定义，一直是无效果的空类。已按 4px 基数补齐：

| 组 | 提供的档位 |
| --- | --- |
| margin | `mt/mr/mb/ml/my-1/2/4/6`、`mb-10` |
| padding | `p-3`、`px-4`、`py-16`、`py-20`、`pb-1` |

**补齐的骨架类**（此前完全没有定义，模板引用了但无样式）：

- `.el-button--primary.is-plain`：浅紫底 + 紫字，与实心主操作形成层级（此前"刷新"和"上传升级包"外观完全相同）。
- `.elite-button` / `.elite-button.tertiary` / `.shadow-btn`。
- `.elite-table`：去掉表格底部 1px 伪元素线，统一表头底色。
- `.elite-dialog`：标题字号、内边距、页脚分隔线。
- `.elite-form`：表单项间距与最后一项的收尾。
- `.card-header-elite`、`.subtitle-elite`、`.title-with-dot`、`.pulse-dot`（含 `active` 呼吸动效 / `offline` 灰态 / `small` 尺寸）。

#### `xdr-frontend/src/views/compliance/ComplianceView.vue`

**问题**：三张统计卡内容互相挤压，被下边界裁切。根因是 `.chart-info` 使用 `position: absolute`，而父容器 `.chart-container` 没有设定高度 —— 绝对定位子元素不撑父容器，父容器高度塌成 0，文字直接溢出卡片。

**改动**：

- 三张卡统一改为 flex 纵向结构（`.stat-card` → `.stat-head` + `.stat-body`），`.stat-card` 设 `min-height: 200px` 保证三卡等高等宽。
- 仪表盘改 `:show-text="false"`，中心数值由 `.gauge-center` 自绘（父容器此时有真实高度，不再塌陷）；圆环尺寸 128、线宽 10。
- 卡片标题 `.stat-title` 限两行，状态徽章 `white-space: nowrap`，长标题"等保 2.0 三级-终端安全"不再压住徽章。
- 「一键加固」改为 `size="small"` 实心按钮，**白字** `#FFFFFF` on `#4F46E5`（对比度 6.3:1，达到 WCAG AA），已通过项自动置灰禁用。
- 「受影响资产」原为 `ElMessage.info('资产详情过滤开发中')` 占位提示，改为 `router.push('/assets')` 跳转资产台账。
- 动作列宽由 120 调整为 132，容纳小号按钮。

#### `xdr-frontend/src/views/upgrade/UpgradeView.vue`

**问题**：左右两栏各占 `span="12"`，单表可用宽度约 500px，却要容纳 5 列（最小总宽 626px）。列标题互相重叠，`fixed="right"` 的操作列浮在「变更说明」文字之上。

**改动**：

- 两栏改纵向堆叠（各占 `span="24"`），表格吃满整行宽度，中间以 `mb-6` 留白。
- 列宽重分配：版本号 96→110、平台/架构 130→190、大小 90→110、「变更说明」`min-width` 120→320。
- 「变更说明」去掉 `show-overflow-tooltip`（与浮层叠加会盖住相邻内容），改为 `.notes-cell` 两行截断 + 原生 `title` 悬浮查看全文。
- 操作列去掉 `fixed`，改为「校验」（描边）+「灰度下发」（主色实心）两个并排小按钮。
- 新增 `formatDateTime`，`2026-12-03T17:08` 统一显示为 `2026-12-03 17:08`。
- 头部 `.header-labels-flex` 补 `gap`，标题与版本下拉不再贴在一起。

#### `xdr-frontend/src/views/baseline/BaselineListView.vue`

- 新增 `formatTime`：后端返回 ISO 串（`T` 分隔），直接渲染既带 `T` 又撑出卡片右边界，统一转 `YYYY-MM-DD HH:mm`。
- 「最近偏差」卡片、统计卡、表格 `updatedAt` 三处统一走该函数。
- `.stat-value-sm` / `.stat-sub` 补 `overflow: hidden; text-overflow: ellipsis; white-space: nowrap`，长文本不再溢出。

#### `xdr-frontend/src/views/policy/PolicyView.vue`

`.header-main` 补 `gap: 24px; flex-wrap: wrap`，新增 `.header-actions { display: flex; gap: 20px; flex-shrink: 0 }`，`.sync-status` 加 `nowrap`。「当前版本 v4」不再被「保存并下发」按钮压住。

#### `xdr-frontend/src/views/user/UserView.vue`

`.elite-select` 原先只有内部 wrapper 设了 `width: 160px`，组件自身无宽度，角色下拉被压成空白小方块、占位文字不可见。改为组件自身 `width: 100%`，外层容器限宽 160。

#### `xdr-frontend/src/stores/auth.ts`

登录响应里的用户名字段是 `loginName`，前端取的是 `data.username`，得到 `undefined` 后又写进 localStorage，成了字符串 `"undefined"`，此后每次读缓存都显示出来。改为按 `loginName → username → realName → 输入值` 依次兜底，并过滤历史遗留的 `"undefined"` / `"null"` 脏值。

#### `xdr-frontend/src/views/asset/AssetListView.vue`

后端返回 `2026-12-04T17:41:49`，原实现 `split(' ')[1]` 取不到值会原样输出整串。改用 dayjs 解析，卡片显示 `12-04 17:46`。

#### `xdr-frontend/src/views/dashboard/DashboardView.vue`

概览统计卡的环比百分比 `2.1% / 0.5% / 12.4% / 8.7%` 是代码里写死的常量，与真实数据无关，会误导态势判断。改为服务端未提供环比时不渲染；`.stat-label` 加 `nowrap`，卡片变窄后「待处理威胁」不再折行。

#### `xdr-frontend/src/views/download/DownloadView.vue`

版本标签写死 `v2.1.0`，与实际产物（v2.2.1）不一致。改为 `agentVersion` 变量，并注明需与 `comm_manager.py` 的 `AGENT_VERSION` 同步。

#### `xdr-frontend/vite.config.ts`

`build.outDir` 由 `../xdr-release-v2.2.1/frontend` 改为 `../xdr-release-v2.2.3/frontend`，保证构建产物与源码同版本。

### 3.3 后端

#### `xdr-server/sql/init.sql`

建库建表都声明了 `utf8mb4`，但**没有 `SET NAMES utf8mb4`**。用 `mysql -e "source init.sql"` 执行时，客户端连接仍是 latin1，中文被二次编码写入 —— `系统管理员` 的 UTF-8 字节被当作 Latin-1 再编码一次，存成 `ç³»ç»Ÿç®¡ç†å‘˜`（十六进制以 `C3A7C2B3` 开头）。

首行补 `SET NAMES utf8mb4;` 后，脚本在任何客户端下执行都按 UTF-8 解析。

已存在的脏数据用以下语句还原（全库排查仅 `user_info.real_name` 一行受影响）：

```sql
UPDATE user_info
SET real_name = CONVERT(CAST(CONVERT(real_name USING latin1) AS BINARY) USING utf8mb4)
WHERE HEX(real_name) LIKE 'C3A7C2B3%';
```

#### 7 个服务的 `application.yml`

JDBC URL 中 `characterEncoding=utf8` / `utf8` 小写写法不一，统一为 `UTF-8`：

```yaml
url: jdbc:mysql://${XDR_DB_HOST:localhost}:${XDR_DB_PORT:3306}/xdr_asset?useUnicode=true&characterEncoding=UTF-8&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true
```

> **重要**：此处**不能**写 `utf8mb4`。`characterEncoding` 要求 Java 字符集名，Connector/J 8 在 `UTF-8` 下会自动与服务端协商 utf8mb4。本轮曾误改为 `utf8mb4`，导致 8 个服务启动即报 `Unsupported character encoding 'utf8mb4'`、登录接口 500，已回滚。

### 3.4 配置与文档

- **`.gitignore`**：发布目录逐版本枚举（`xdr-release-v1.0/` … `xdr-release-v2.2.3/`）。单个发布包 350MB 量级，漏登记会被 `git add -A` 整体带入。
- **`CHANGELOG.md`**：新增 v2.2.1、v2.2.2、v2.2.3 三节，记录根因、改法与验证。
- **`docs/local_test_guide.md`**（新增）：9 章本地启动测试手册 —— 环境要求、基础设施（MySQL 3307 容器 / Redis）、后端 9 模块启动、前端 dev、Agent 运行、6.2 验证清单、停止与重置、FAQ 11 条、命令速查。

---

## 四、验证记录

| 验证项 | 方法 | 结果 |
| --- | --- | --- |
| 类型检查 | `vue-tsc --noEmit` | 通过，0 error |
| 接口冒烟 | `scripts/smoke_e2e.py` | 29/29 通过 |
| 页面复核 | 浏览器逐页巡检 8 个页面 | 统计卡等高、表格列不重叠、按钮白字清晰、时间格式统一 |
| Agent 代理绕过 | 死代理对照（`127.0.0.1:9`） | 默认 Session 报 `ProxyError`，修复后同一目标返回 HTTP 401，确认直连生效 |
| Agent 实机 | 打包 exe 在 `HTTP_PROXY` 指向死端口的环境下运行 | 注册成功、心跳成功、策略应用 v3、资产上报 477 项 |
| 配置回写 | `re_register: true` 换 ID 路径 | 注释、空行、字段顺序完整保留，仅两行变化 |
| 中文编码 | 全库 `HEX()` 排查 | 仅 1 行受影响，已还原，页面显示正常 |
| 服务健康 | 8 个端口探测 + 网关登录 | 8/8 在线，登录返回正常 |

**未覆盖**：基线页当前仅 6 条记录，未触发分页控件，翻页逻辑未在浏览器实测；Agent 策略运行期参数热生效仅验证了版本号机制。

---

## 五、部署与升级注意事项

1. **JDBC 字符集**：`characterEncoding` 必须写 `UTF-8`。若沿用旧配置包，注意不要出现 `utf8mb4` 写法，否则服务启动即失败。
2. **数据库初始化**：新建环境请使用本版 `init.sql`（含 `SET NAMES utf8mb4`）。已上线环境若存在中文乱码，按 3.3 节语句修复。
3. **发布包**：`xdr-release-v2.2.3/`，含 `backend/`（7 个 jar）、`frontend/`（dist）、`agent/`（exe + config.yaml）、`deploy.sh`、`nginx.conf`、`部署说明.md`。
   终端 Agent 可执行文件 SHA-256：
   ```
   c7d409db7a6ced32f0158f6f6c4c1e187af61e1954300684d652f27fe5e9fe33
   ```
4. **Agent 配置**：发布包内 `agent/config.yaml` 的 `server_url` 当前为 `http://127.0.0.1:8000`（本地联调值）。交付部署前需改为实际服务端地址；`comm` 段保持 `trust_env: false` 即可避开终端代理软件干扰，确需走代理时显式填 `comm.proxy`。
5. **前端构建**：`vite.config.ts` 的 `outDir` 已指向 `xdr-release-v2.2.3/frontend`。下一版本建新发布目录时，需同步修改 `outDir` 与 `.gitignore`，两者缺一都会导致产物进仓库或构建到旧目录。
6. **浏览器缓存**：本轮样式改动集中在 `style.css`，升级后建议强制刷新（Ctrl+F5），避免旧 CSS 缓存。

---

## 六、遗留与后续

- `xdr-release-v2.2.0/`、`xdr-release-v2.2.3/` 均在 `.gitignore` 中，不影响版本管理；旧目录是否删除仅涉及磁盘占用，可按需保留。
- `docs/optimization_backlog.md` 中的 12 项优化项未纳入本轮，待排期。
