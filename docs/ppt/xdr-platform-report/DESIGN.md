# DESIGN.md — XDR 平台阶段汇报（工具汇报）

## 一、全局约定

### ① 画布与安全区
- 画布 1280×720，padding 上下左右各 60px，内容区 1160×600（y 60–660）
- 页眉无（不设章节导航）；标题区 y 60–118（标题 34px + 下方 1px 贯通细线）；正文区 y 164–660；页脚 y 680–700（14px）
- 页脚左：`XDR 轻量化终端安全检测系统 · v2.10.0`；页脚右：页码 `03 / 12`

### ② 配色（深海商务蓝）
| 槽位 | 色值 | 用途 |
|---|---|---|
| 底色 | `#FFFFFF` | 页面背景 |
| 正文色 | `#26282E` | 标题 / 正文；辅助字 `#6B7280` |
| 主色 | `#234B80` | 编号 / 图表主系列 / 结论条底 / 强调数字 |
| 辅色 | `#4A73A8` | 图表第二系列 / 辅助色块 |
| 强调色 | `#1A3358` | 深色标题条 / 关键判断（一页 ≤1 处） |
| 浅色 | `#82A1C4` | 卡片底（10% 档 `#EDF1F6`） |
| 分隔 | `#D3DBE5` | 细线 / 分隔条 |

卡片底统一 `#EDF1F6`（主色 8–10% 浅底），标题条 `#234B80` 或 `#1A3358` 实底白字；不用描边空框。

### ③ 字体系统
- 中文：腾讯体 W7（标题）/ W3（正文），回退 微软雅黑
- 西文与数字：Arial
- 字号阶梯：封面主标 60｜章节大字略｜页标题 34｜分区小标 27｜正文 19–20｜KPI 大数字 48｜图表标签 14｜页脚 14

### ④ 视觉母题
页标题右下角 1px 贯通细线（全篇只落标题一处）；页脚固定左侧系统名 + 右侧页码。

### ⑤ 配图清单
不使用位图。全篇以结构图、图表、色块承载视觉，避免风格不统一。

## 二、逐页设计

### P1 封面
- type: cover ｜ role: hero ｜ rhythm: peak ｜ layout: 左文右色块（非对称 62:38）
- visual: 右侧深色块 + 3 个数字竖排
- density: 字数约 70 / 无图 / 留白约 40%
- anti_pattern: 禁止居中对称排版；禁止在封面放表格或 KPI 卡片组
- description: 主标「从能看见，到能判断」，副标「XDR 轻量化终端安全检测系统 · 阶段汇报」，右下角 v2.10.0 / 2026-12；右色块竖排 9 个微服务、12 个功能页面、204 项自测。

### P2 目录
- type: catalog ｜ role: supporting ｜ rhythm: valley ｜ layout: 四行编号清单 + 贯通细线
- visual: 编号 01–04 + 章节名 + 一句说明
- density: 字数约 90 / 无图 / 留白约 35%
- anti_pattern: 禁止四卡片预览；禁止放图表
- description: 01 平台现状 02 双视角看板 03 智能问答与大模型 04 质量与下一步。

### P3 一页看全：平台已经跑通「看见 → 判断 → 建议」三段
- type: content ｜ role: hero ｜ rhythm: peak ｜ layout: 顶部 4 KPI 卡 + 下方横向条形图（模块完成度）
- visual: Chart barChart（barDirection='bar'，8 个模块完成度）+ KPI 四联卡
- density: 字数约 180 / 图 1 张 / 留白约 25%
- anti_pattern: 禁止把 8 个模块写成一段话；禁止 KPI 卡占满整页无图
- description: KPI：9 个后端服务、12 个功能页面、204 项自测通过、2 种使用视角；下方条形图给资产/基线/威胁/合规/策略/分发/问答/看板 8 个模块的完成度（已上线 100、部分 70 等），并注明口径「按功能验收项计，非代码行数」。

### P4 架构：终端采集、网关收口、九个服务各管一段
- type: content ｜ role: supporting ｜ rhythm: valley ｜ layout: 纵向四层结构图（终端 / 网关 / 服务 / 数据）+ 右侧三条说明
- visual: 分层色带 + 服务名小卡
- density: 字数约 230 / 图 1 组 / 留白约 25%
- anti_pattern: 禁止把 9 个服务画成 9 个等大卡片横排；禁止省略数据层
- description: 终端层 Windows 探针（采集 60s、心跳 300s、指令 10s、取证 1h，Win10/11 与 Win7 双包）；网关 8000 做 JWT 校验与身份透传；业务服务 8001–8008 各自独立库；数据层 MySQL8 + Redis7；右侧说明「服务间只用 REST，无注册中心与消息队列，部署简单」。

### P5 数据怎么进来：四条采集线、三类实时检测
- type: content ｜ role: supporting ｜ rhythm: valley ｜ layout: 左侧流程箭头带（采集→归一化→增量上报→比对/检测→告警）+ 右侧六项清单编号块
- visual: 流程色块 + 编号清单
- density: 字数约 240 / 图 1 组 / 留白约 25%
- anti_pattern: 禁止把采集项写成无编号的 bullet；禁止箭头悬空
- description: 采集线：进程/网络/软件/USB/登录/账号；检测：命令 4688、PowerShell 4104、诱饵文件勒索、正则签名；上报增量、每 1 小时强制全量；基线快照由服务端比对。

### P6 管理视图：回答「投多少、归谁管」
- type: content ｜ role: supporting ｜ rhythm: valley ｜ layout: 左侧 5 项 KPI 列表 + 右侧七个区块的环心放射（区块名 + 缺口标注）
- visual: 环心「全网」+ 7 段环形 + 右侧区块说明
- density: 字数约 260 / 图 1 组 / 留白约 30%
- anti_pattern: 禁止用假数据编造部门排名；禁止把缺口写成 0
- description: 七个区块：态势结论、5 项 KPI、部门风险排名、合规达标、运营效能、重点事件、待决策事项；缺数据处显示破折号与原因（部门未登记、无处置记录、合规全为 WARNING 时不计算达标率）。

### P7 运营视图：回答「先处理哪一条」
- type: content ｜ role: supporting ｜ rhythm: valley ｜ layout: 左待办队列（P0/P1/P2 胶囊）+ 右处置工作台六类证据
- visual: 队列行 + 证据清单
- density: 字数约 250 / 图 1 组 / 留白约 25%
- anti_pattern: 禁止把 6.4 万条流量记录塞进工作台；禁止三列等分
- description: 班次进度与值班统计、今日待办按优先级排序、处置工作台只留进程/端口/软件/USB/登录/入侵痕迹、误报治理（按「已忽略」近似，写明口径）、值班交接 4 项。

### P8 智能问答：规则引擎出底稿，答案能追到数据
- type: content ｜ role: supporting ｜ rhythm: valley ｜ layout: 上流程箭头带（提问→意图→角色→查询→装配→回答）+ 下三块说明
- visual: 流程色块 + 三个说明卡
- density: 字数约 250 / 图 1 组 / 留白约 25%
- anti_pattern: 禁止写成「AI 自动分析」这类空话；禁止只说能力不说边界
- description: 5 个角色分管理（overview/governance）与运营（threat/response/compliance），事实层共用、说法层分离；7 个只读 Skill；回答固定四段（判断/依据/建议/追问）；空结果与失败分开呈现，不静默省略。

### P9 大模型接入：只改说法，不改事实
- type: content ｜ role: hero ｜ rhythm: peak ｜ layout: 左流程（底稿→改写→守卫→输出/回退）+ 右三道守卫编号块 + 底部结论条
- visual: 流程 + 守卫清单 + 结论条
- density: 字数约 260 / 图 1 组 / 留白约 25%
- anti_pattern: 禁止把大模型画成问答主链路；禁止不提降级
- description: 规则引擎先产含数字的底稿，模型只做措辞或追加研判；三道守卫：数字白名单、标题锁定、长度下限；失败/超时/被拦一律回退规则并在回答标注原因；三种参与方式 wording/analysis/full。

### P10 质量：204 项自测覆盖五条链路，问答单轮 0.2 秒
- type: content ｜ role: supporting ｜ rhythm: valley ｜ layout: 左柱形图（五套自测项数）+ 右横向条形图（四个接口响应时间）+ 底部结论
- visual: 两个 Chart
- density: 字数约 150 / 图 2 张 / 留白约 25%
- anti_pattern: 禁止只报通过数不报耗时；禁止两图都用纵向柱形（一列一横）；禁止两图共用同一数值轴
- description: 自测 44/48/24/43/45，合计 204 项全绿；接口耗时：管理视角 192ms、绑定终端 1406ms、看板 manage 137ms、ops 254ms；资产聚合补覆盖索引后 2.5s→0.1s。

### P11 缺口与下一步：四件事按优先级排
- type: content ｜ role: supporting ｜ rhythm: valley ｜ layout: 三列配对（问题→动作→结果/时点）四行
- visual: 配对行 + 优先级胶囊
- density: 字数约 260 / 图 1 组 / 留白约 25%
- anti_pattern: 禁止把诉求藏到结尾一句；禁止无责任人无时点
- description: 部门与责任人未登记→补录引导 + 批量 SQL；Win7 采集缺口→约 2.5 人日；真实大模型 API 待提供→拿到后连通测试与 hybrid 实测；Agent 自保护与国产化适配→P2 阶段。

### P12 封底
- type: ending ｜ role: hero ｜ rhythm: transition ｜ layout: 大字收束 + 主色块
- visual: 一句主张
- density: 字数约 30 / 留白约 55%
- anti_pattern: 禁止放联系方式与二维码；禁止重复目录
- description: 「先让每台终端说得清，再让每条告警判得准。」+ 版本信息。
