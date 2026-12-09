# 基线审计 / 防护策略 / 合规建议 —— 有效性与升级方案设计

> 版本：v1.0 · 2026-12-08
> 范围：只做设计，不含实现。目标是为 P1 阶段的"配置合规能力"定方向。
> 评估基准：当前仓库 `master`（v2.4.2）。

---

## 一、结论先行

| 能力 | 判定 | 一句话理由 |
|---|---|---|
| **基线审计** | 🟡 部分有效 | 漂移检测真实可用，但它只回答"变没变"，不回答"该不该"。没有标准基线模板，每台终端各学各的，无法用于统一加固 |
| **防护策略** | 🔴 基本无效 | 策略 JSON 里 4 组字段只实现了 3 个生效项，`usb` 与 `commands.rules[].action` 从未被 Agent 读取；没有任何阻断能力，本质是"检测上报阈值配置" |
| **合规建议** | 🔴 结论不可信 | 标准声明 6 项检查，实际只产出 4 项，缺失项在前端静默消失；严重级别由前端按结论反推；"一键加固"是一个只弹对话框的假按钮 |

三个模块还互不相连：基线发现偏差不会转成合规失败项，合规失败项不会生成整改任务，整改完不会自动复验。**目前是三个看板，不是一条闭环。**

---

## 二、现状核查（附代码证据）

### 2.1 基线审计

| 项 | 现状 | 证据 |
|---|---|---|
| 维度 | 5 类：PROCESS / PORT / USB / LOGIN / SOFTWARE | `baseline_reporter.py:23` |
| 流程 | 学习期 → 生成基线（LEARNING）→ 人工确认（ACTIVE）→ 快照比对 | `Baseline.status` 枚举、`snapshotCompare` |
| 比对 | 服务端 `doCompare` 出 added/removed/modified | `BaselineService.java:239-270` |
| 告警 | 有新增项且与上次 diff 不同、或超过冷却期才告警 | `shouldAlert()` `:370-385` |
| 缺口 | ①只比"变化"，不做"是否符合标准" ②无模板基线（不能给 100 台下发同一份） ③无修改归属（谁改的） ④USB/LOGIN 维度只有采集没有判定规则 | — |

**判定**：作为"漂移检测"是有效的，实现也干净（冷却去重、版本化、趋势表都做了）。但它被叫作"基线审计"会误导——**它审的是"和昨天比"，不是"和标准比"**。等保/CIS 意义上的基线审计，需要的是后者。

### 2.2 防护策略

| 项 | 现状 | 证据 |
|---|---|---|
| 模型 | 一条 policy 记录 = scope(GLOBAL/GROUP/AGENT) + content(JSON) + version | `policy` 表 |
| 优先级 | AGENT > GROUP > GLOBAL，服务端算完给 Agent | `PolicyService.getEffectivePolicy` |
| Agent 侧 | 只应用 3 个字段 | `policy_sync.py:_apply()` |
| 实际生效 | ✅ `commands.minLevel`（命中等级低于阈值就不上报）<br>✅ `alert.minLevel`（同上）<br>✅ `ransomware.enabled`（诱饵文件投放开关） | `policy_sync.py:70-95` |
| **未生效** | ❌ `usb.enabled / mode: READ_ONLY / scope` —— Agent 全仓无 USB 管控代码，只有 `lsusb` 采集<br>❌ `commands.rules[]`（自定义规则、`action: BLOCK`）—— 未被解析，规则仍来自本地 `rules.json`<br>❌ `ransomware.threshold / actions` | `grep -rn "usb" xdr-agent/agent` 只命中采集器 |
| 阻断能力 | 无。`min_level` 只过滤"要不要报"，不拦截执行 | `command_monitor.py:248` |

**判定**：这是最严重的问题——**策略页上写着"USB 只读"，实际什么都没发生**。这类"配置了但静默不生效"比"没有这个功能"更危险，因为它给运营人员虚假的安全感。产品对外交付时，这一条会被审查方直接抓住。

### 2.3 合规建议

| 项 | 现状 | 证据 |
|---|---|---|
| 判定位置 | **Agent 本地硬编码**，183 行 | `agent/compliance/checker.py` |
| 检查项 | Windows 4 项、Linux 2 项 | 同上 `run()` |
| 标准定义 | 内置 1 个「等保 2.0 三级 - 终端安全」，声明 6 个 key | `init.sql:339-343` |
| **错位** | 标准声明 6 项：`PASSWORD_COMPLEXITY` `LOCKOUT_THRESHOLD` `AUDIT_PROCESS` `AUTORUN_REVIEW` `ANTIVIRUS` `PATCH_LEVEL`；<br>Agent 实际只产出前 4 项 → **防病毒、补丁级别永远没有结论** | `grep "_item("` 只出现 4 个 key |
| 服务端 | 只做归档（有则更新、无则插入），不算分、不判定 | `ComplianceService.java` 62 行 |
| 前端合成 | findings 直接来自 Agent 上报的 details，**不与标准的 key 清单做左连接** → 缺失项消失，页面"全部通过" | `ComplianceView.vue:276-287` |
| 严重级别 | 前端按结论反推：FAIL→HIGH / WARNING→MEDIUM / PASS→LOW | `ComplianceView.vue:283` |
| 修复建议 | 取 Agent 的 `message` 字符串，没有命令、没有文档链接、没有风险说明 | 同上 `:285` |
| 一键加固 | `ElMessageBox.alert()` —— 弹个框就结束 | `ComplianceView.vue:321-326` |

**判定**：看起来最完整（有标准、有评分、有建议、有导出），实际结论**不可信**：声明 6 项只查 4 项，缺的两项恰恰是等保里权重很高的"恶意代码防范"和"补丁管理"。用户看到 100 分，实际是"4 项里 4 项过"，那两项根本没测。

### 2.4 三者关系

```
基线（漂移） ──✗── 合规（标准检查）
     │                  │
     ✗                  ✗
     └──── 策略（阈值） ── 整改任务（不存在，只有弹窗）
```

没有一条自动链路。运营人员要在三个页面之间手工搬运信息。

---

## 三、根因

不是功能没写全，是四个结构性选择错了：

1. **判定放在了 Agent 端**。规则写死在 Python 里，改一条规则 = 发一次新版探针。这是"合规能力"最致命的约束——CIS 基准一年更新几版，等保测评每年都要调，探针不可能跟着发。
2. **"基线"被理解成"自学习"**。自学习适合发现异常，不适合表达合规要求。两者应该是并存的两条线，不是一个东西。
3. **"策略"被当成"配置"**。真正的策略要能约束行为（只读、拒绝、隔离），当前只有上报阈值。
4. **标准与检查项没有数据层面的绑定**。标准是 JSON 字符串，检查是硬编码 key，两边靠"人眼对齐"，一错位就静默漏检。

---

## 四、开源生态盘点

先回答第二个问题：**有，而且很成熟。但要看许可，不能直接搬。**

| 项目 | 许可 | Star | 能借什么 | 不能借什么 |
|---|---|---|---|---|
| **ComplianceAsCode/content**（原 SCAP Security Guide） | Other（多数内容 Apache-2.0） | ~2.9k | rule 的组织方式：title / rationale / severity / 多标准标识（CCE、NIST ID、STIG ref）；CIS、STIG、PCI-DSS profile 的**条款清单** | 不引入 `oscap` 运行时；XCCDF/OVAL XML 不能直接用 |
| **Wazuh**（SCA 模块） | **GPL-2.0** | ~17.8k | SCA policy YAML 的字段结构（`checks` / `condition` / `rules` / `remediation` / `compliance`）；"每策略得分 + 失败项 + 建议"的页面表达 | **GPL 传染**：只能借"格式与字段命名"的设计思想，YAML 原文不能粘进闭源产品 |
| **dev-sec/linux-baseline / windows-baseline** | **Apache-2.0** | 781+ | InSpec controls 里的**检查逻辑与阈值**，可直接翻译（许可友好，保留 NOTICE 即可） | 不引入 Ruby / InSpec 运行时 |
| **Golin**（等保 2.0 核查） | 需逐一确认 | — | 等保 2.0 三级的**检查项分组与清单**（Linux/Windows/数据库/网络设备） | 不复制代码，只对照条款 |
| **RiskScanner**（飞致云） | **GPL-2.0** | — | 产品形态：预检报告、YAML 规则 DSL、最佳实践建议、等保 2.0 分类导航 | GPL，不复制代码 |
| **osquery** | Apache-2.0 / GPL-2.0 双许可 | ~22k | "用 SQL 描述终端事实"的思路；Windows/Linux 事实表清单可作采集原语设计参考 | 不打包 `osqueryd`（体积 + 许可 + 运维成本） |
| **dev-sec/ansible-collection-hardening** | Apache-2.0 | — | 整改脚本片段（Ansible task 可转 PowerShell / bash） | 不引入 Ansible 控制节点 |

**选型结论**：
- **语料来源**：以 **dev-sec（Apache-2.0）** 为主、ComplianceAsCode 的条款清单为辅。避开 GPL 项目的文本。
- **格式灵感**：Wazuh SCA 的 YAML 结构最贴近我们要的形态，只用"字段名与层级"这种不受版权保护的思想。
- **运行时**：一个都不引入。Agent 是 PyInstaller 单文件 exe，塞 Ruby（InSpec）或 C 工具链（oscap）会让体积从 22MB 涨到 80MB+，且 Windows 兼容性是灾难。

---

## 五、目标设计

### 5.1 分层

```
┌─────────────────────────────────────────────────┐
│ 展示层   合规视图(按标准/条款) │ 基线视图(漂移+标准) │
├─────────────────────────────────────────────────┤
│ 映射层   control ↔ rule 映射矩阵（一条 rule 可挂多个标准条款）│
├─────────────────────────────────────────────────┤
│ 判定层   规则引擎（服务端）  ← 规则 YAML 热更新，不动 Agent   │
├─────────────────────────────────────────────────┤
│ 事实层   Agent 只采集原子事实（registry/command/file/wmi/audit）│
└─────────────────────────────────────────────────┘
```

**核心变化：Agent 从"判定者"退化成"采集者"。** 它只回答"这台机器上 HKEY...\PasswordComplexity 的值是多少"，不回答"合不合规"。判定全在服务端，规则改了立刻生效。

### 5.2 规则 DSL（YAML）

```yaml
id: WIN-ACCT-001
title: 口令复杂度策略
severity: HIGH              # 由规则声明，不由前端反推
platform: [windows]
applies_to:                 # 适用性条件，避免一刀切误报
  os_version: ">=10.0"
  role: [workstation, member_server]   # 域控不适用

collect:                    # 只描述"取什么事实"，不含判定
  - id: complexity
    type: registry
    path: HKLM\SYSTEM\CurrentControlSet\Control\Lsa
    value: PasswordComplexity
  - id: min_len
    type: command
    cmd: net accounts
    parse: { regex: "Minimum password length:\\s+(\\d+)" }

expect:                     # 判定表达式，服务端求值
  all:
    - fact: complexity
      op: eq
      value: 1
    - fact: min_len
      op: gte
      value: 8

evidence:                   # 失败时给运营看的实据（不是空话）
  template: "复杂度={complexity}，最小长度={min_len}"

remediation:                # 整改（P2 才执行，P0 仅展示命令）
  type: command
  shell: powershell
  run: |
    net accounts /minpwlen:8
    secedit /export /cfg C:\xdr\sec.inf
  idempotent: true
  risk: LOW                 # 低风险可自动，高风险必须人工确认
  rollback: "net accounts /minpwlen:{prev}"

mapping:                    # 条款映射：一条规则可挂多条
  - standard: mlps-l2.0-l3
    control: "8.1.4.1 身份鉴别-口令复杂度"
  - standard: cis-win2019
    control: "1.1.5"
refs:
  - "https://learn.microsoft.com/..."
  cwe: CWE-521
```

**为什么是 YAML 而不是 JSON**：规则要给人改、要能写注释、要能带多行脚本。JSON 写不了多行 shell，也没注释。

### 5.3 事实采集原语（Agent 侧，收敛到 5 类）

| 原语 | 用途 | 平台 |
|---|---|---|
| `registry` | 读注册表值 | Windows |
| `command` | 执行白名单命令 + 正则/JSON 解析 | 双平台 |
| `file` | 读文件内容/权限/存在性 | 双平台 |
| `wmi` | WMI 查询（补丁、服务、账户） | Windows |
| `audit` | `auditpol` / `auditd` 策略查询 | 双平台 |

规则只能引用这 5 类，**不能内嵌任意脚本**（避免规则变成远控后门）。`command` 必须白名单化（`net accounts`、`secedit /export`、`sshd -T`、`sysctl -a` 等），白名单随探针内置，不接受服务端下发新命令——除非走 P2 的签名整改通道。

### 5.4 数据模型（新增 3 张表，改 1 张）

```sql
-- 规则库：文件随 jar 发布，DB 只存"启用状态 + 自定义覆盖"
rule_overlay (
  rule_id VARCHAR(64) PK, enabled TINYINT, severity_override VARCHAR(16),
  params JSON, updated_by VARCHAR(50), updated_at DATETIME
);

-- 检查结果：一次采集一条事实，按 rule 聚合
check_result (
  id, agent_id, rule_id, status(PASS/FAIL/WARNING/ERROR/NOT_APPLICABLE),
  severity, evidence JSON, fact_snapshot JSON, rule_version,
  collected_at, created_at,
  UNIQUE KEY (agent_id, rule_id)        -- 只保留最新，历史进 check_history
);

-- 条款映射（标准侧，可后台维护）
compliance_control (
  id, standard_id, control_key, title, severity,
  mapped_rules JSON,   -- ["WIN-ACCT-001","WIN-ACCT-002"]
  weight INT, deleted
);

-- 整改任务（P2）
remediation_task (
  id, agent_id, rule_id, action(DRY_RUN/APPLY/ROLLBACK),
  status(PENDING/SENT/SUCCESS/FAILED/VERIFIED),
  before_evidence JSON, after_evidence JSON, operator, created_at
);
```

`compliance_standard.content` 从"检查项清单"降级为"标准元信息"，条款清单移到 `compliance_control` —— 这样才能做**左连接**：某条款没有对应检查结果时显示"未采集"，而不是从页面上消失。

### 5.5 判定流程

```
Agent 每 N 小时 / 收到策略变更
   ↓ 上报 facts（仅原始值，无结论）
compliance-service RuleEngine
   ↓ 1. applies_to 过滤 → 不适用的记 NOT_APPLICABLE（不参与扣分）
   ↓ 2. expect 表达式求值 → PASS / FAIL / ERROR（采集失败）
   ↓ 3. 落 check_result（含 fact_snapshot 作为证据）
   ↓ 4. 按 compliance_control 汇总：得分 = Σ通过权重 / Σ适用权重
合规视图 / 基线视图 / 整改任务
```

得分公式必须**分母只算适用项**。当前实现的隐含分母是"Agent 实际报了几项"，这是漏检还能拿 100 分的根本原因。

### 5.6 策略能力的重新定义

| 层级 | 内容 | 实现方式 | 阶段 |
|---|---|---|---|
| L1 检测配置 | 命中等级阈值、告警阈值、诱饵开关 | 现状已有 | ✅ 已实现 |
| L2 规则启用 | 按 scope 启用/禁用某批合规规则、调整阈值参数 | `rule_overlay` + 策略引用规则集 | P1 |
| L3 系统策略下发 | USB 只读/禁用、屏幕锁定、RDP 限制 | **用系统自带机制**：Windows 注册表 + `Deny_All_USB` 组策略项；Linux `usbguard`。不写驱动 | P2 |
| L4 运行期阻断 | 结束可疑进程、隔离主机 | `ResponseCommand` 已有 KILL_PROCESS / ISOLATE 通道，需补执行器与回执 | P2 |

**明确不做内核驱动级拦截**（如 inline hook、文件过滤驱动）。理由：需要 WHQL 签名、蓝屏风险、与国产化 OS 适配成本极高，收益远小于风险。L3 用系统机制能达到"USB 只读"这类等保刚需，够用。

### 5.7 整改建议从"文案"变"可执行"

三层递进，风险递增：

1. **展示**（P0）：结构化建议 = `{原因, 命令, 文档链接, 风险等级, 是否需要重启}`
2. **演练**（P1）：`DRY_RUN` —— 下发脚本只做 `-WhatIf` / `--dry-run`，回传预期变更，不动系统
3. **执行**（P2）：签名脚本 + 二次确认 + 操作人记录 + 执行前后证据 + 自动复验；高风险项（如改审计策略）强制走审批

---

## 六、与现有代码的对应改动

| 模块 | 文件 | 改动 |
|---|---|---|
| Agent | 新增 `agent/compliance/fact_collector.py` | 5 类采集原语 + 命令白名单，替代现有 checker 的判定逻辑 |
| Agent | `agent/compliance/checker.py` | 删掉 4 个 `_check_*` 硬编码判定，改为"按规则清单采集事实并上报" |
| Agent | `agent/policy/policy_sync.py` | 补 `usb`、`commands.rules`、`ransomware.threshold` 的解析；**未实现的字段要显式告警**，不能静默忽略 |
| 服务端 | 新增 `compliance-service/rule/RuleEngine.java` | 规则加载（classpath YAML + overlay）、表达式求值、`applies_to` 过滤 |
| 服务端 | `ComplianceService.java` | 从"归档"改为"判定 + 记录 + 汇总"，62 行会扩到 300 行左右 |
| 服务端 | `compliance_control` 表 + 后台维护接口 | 条款映射可配置 |
| 服务端 | 新增 `baseline-template`（P1） | 模板基线：一份 ACTIVE 基线可下发给多台，支撑"统一加固" |
| 前端 | `ComplianceView.vue` | findings 改为"标准条款左连接结果"；severity 用标准定义；缺失显式标"未采集"；一键加固接整改任务 |
| 前端 | `BaselineView.vue` | 增加"标准基线 / 自学习基线"切换与模板下发入口 |

---

## 七、分阶段路线

### P0：规则引擎 MVP（先把"结论不可信"修掉）

- 规则 YAML 落地 6 条（覆盖现有标准声明的 6 项，补齐 `ANTIVIRUS`、`PATCH_LEVEL`）
- Agent 改为上报 facts；服务端判定
- 合规页做条款左连接，缺失显示"未采集"，severity 取标准定义
- 得分分母改为"适用项数量"
- **验收**：
  - 同一份 facts 重放判定结果一致（幂等）
  - 6 项全部有结论，无静默缺失
  - 改一条规则阈值，不发探针、只重启服务即生效
  - 采集失败的项是 `ERROR` 而不是 `PASS`

### P1：规则库 + 双基线（把"能查 4 项"变成"能查 50 项"）

- 规则扩到 40~60 条：Windows（账户策略/审计策略/防火墙/RDP/自动更新/补丁/SMB 签名/凭据保护）；Linux（sshd 加固/密码策略/审计/关键文件权限/SELinux/内核参数）
- 基线新增"模板基线"，与自学习基线并存：模板管"该不该"，自学习管"变没变"
- 建议结构化（命令 + 文档 + 风险）
- **验收**：
  - 对选定子集的 CIS 覆盖 ≥ 60%
  - 抽检 30 条失败项，误报率 < 10%
  - 一条模板基线可一次下发 10 台终端并全部生效

### P2：闭环（把"看板"变成"能干活"）

- `remediation_task` + 签名脚本 + DRY_RUN + 回执 + 自动复验
- 策略 L3：USB 只读/禁用（注册表 / usbguard）
- 策略 L4：进程结束、主机隔离的执行器与回执
- **验收**：
  - 整改成功率、复验通过率可统计
  - 策略字段与执行能力一一对应，写进契约测试：**配置了却未生效 = 测试失败**
  - 高风险整改必须走审批，无审批直接执行 = 越权

---

## 八、关键取舍

| 决策 | 选择 | 理由 | 放弃的方案 |
|---|---|---|---|
| 判定位置 | 服务端 | 规则热更新是合规能力的生命线；CIS/等保年年变，探针发不出去 | Agent 本地判定（现状，改规则要发版） |
| 规则运行时 | 自研轻量表达式 | 规则只是"取值 + 比较 + 与或"，不需要图灵完备 | 引入 oscap / InSpec（体积与兼容性灾难）、嵌入式 JS 引擎（攻击面） |
| 基线模型 | 自学习 + 模板双轨 | 两者回答不同问题，互相替代会丢能力 | 只保留自学习（现状）、只保留模板（丢失异常发现） |
| 整改执行 | 系统机制 + 签名脚本 | 可回滚、可审计、不碰内核 | 内核驱动拦截（蓝屏 + 签名 + 国产化适配成本） |
| 开源使用 | 只借语料与格式，不引运行时 | GPL 传染 + 体积 | 直接集成 Wazuh SCA / oscap |

---

## 九、风险与依赖

1. **权限**：部分事实（审计策略、补丁列表）需管理员/SYSTEM。探针已是 SYSTEM 计划任务，可行；用户态场景要保留 `WARNING` 降级而不是误判 `FAIL`（现有设计已这么做，要延续）。
2. **误报**：单机差异大。必须做 `applies_to`（域控 vs 工作站、服务器 vs 办公机），否则 50 条规则会在客户端炸出上百条"不合规"。
3. **整改破坏性**：DRY_RUN 不是可选项。改审计策略、关服务这类操作，一旦批量执行出错就是生产事故。
4. **许可**：GPL 项目（Wazuh、RiskScanner）只能读设计，不能复制 YAML/代码进闭源产品；dev-sec 的 Apache-2.0 内容可翻译使用但需保留 NOTICE。
5. **国产化**：麒麟/统信的部分配置路径与 RHEL 不同，Linux 规则要按发行版分支，不能写死 `/etc/ssh/sshd_config` 的假设。

---

## 十、明确不做

- 不做内核驱动 / 文件过滤驱动级的实时阻断
- 不引入 oscap、InSpec、osqueryd 作为运行时依赖
- 不做"一键全自动加固"（批量改配置必须有演练与审批）
- 不在本期做 RBAC / 审批流（属 P3，但整改执行会依赖它，需提前留接口）

---

## 附：给决策者的三句话

1. **基线**能用，但名字骗人——它是"变化检测"，不是"合规审计"，两者要并存。
2. **策略**目前是空的——页面上配了 USB 只读，机器上什么都没发生，这是交付时最容易被抓住的问题。
3. **合规**的分数不可信——声明 6 项只测 4 项，漏掉的两项恰好是等保重点。修这个不需要新功能，只需要把判定搬到服务端、把条款和检查项做左连接。
