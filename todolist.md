# 待办清单

## 1. 部署前必须处理

### 管理员默认口令仍是 `admin/admin123`

`init.sql` 的种子哈希对应 `admin123`（已用 bcrypt 实测确认），而本仓库是公开的，
等于把管理员口令写在文档里。

**为什么这次没做**：把随机口令写进 `.env` / 生成脚本时被本机安全策略拦下
（含口令字段的配置写入需要人工批准，两次均超时）。这个限制是对的，没有绕过。

**下次怎么做（任选其一）**：
1. 首次登录后在页面「修改密码」改掉 —— 最省事，但要求部署后 5 分钟内就有人来改；
2. 离线生成 bcrypt 哈希（`$2a$10$` 前缀、60 字符），用参数化方式写库：
   ```bash
   # 不要把 $2a$10$... 直接拼进 mysql -e 的字符串：$ 会被 shell 展开，
   # 写进库只剩 56 字符，登录恒 401（本项目踩过一次）
   ```
3. 在 `init.sql` 里换成自己的哈希后再初始化 —— 只对全新库有效。

---

## 2. agent

### 网络
- 考虑多网卡情况，获取网卡IP和mac地址

---

## 低优先级

### 策略拦截（下发阻断）
现状核查结论（2026-12-29）：**一行拦截代码都没有**，当前不具备该能力。

- 策略下发只作用于命令行审计：`PolicyManager.Sync()` 拿到 content 后
  仅处理 `commands.minLevel` / `commands.rules[]`（正则匹配命令行，`action=BLOCK`
  时对命中 pid 执行 `syscall.Kill(SIGKILL)`）与 `alert.minLevel`；
  `usb` 打一行日志后忽略，`ransomware` 完全不读。
  与网络层拦截（封 IP / 封端口 / 断网）无关。
- `ISOLATE` 只存在于三处注释和 SQL 列注释，探针 `runCommands` 的三个 case 是
  `TERMINATE_PROCESS`/`TERMINATE`、`DELETE_FILE`、`INTRUSION_SCAN`，
  传入 `ISOLATE` 直接走 default 返回"不支持的指令类型"。
- `AlertService.executeResponse()` 第一道校验是
  `if (!hasText(alert.getResponseAction())) throw`，而 `setResponseAction`
  全仓零命中 —— 告警页"执行响应"按钮目前必然报"该告警无建议响应动作"。
- 命名三套不一致：`ResponseCommand` 注释写 `KILL_PROCESS`，
  探针实现 `TERMINATE_PROCESS`，前端勾选框 `ISOLATE_HOST`。

若要实现，建议顺序：
1. 先收紧服务器 22 端口暴露（运维动作，零代码，数据量可掉 90%）
2. 扫描检测观测模式跑满两周，用真实数据校准阈值
3. 再做"封本机出站"：新增 `BLOCK_OUTBOUND`，探针侧 ipset/iptables，
   必须有自动解封（durationSec 到期 + 进程重启清理）和服务端地址白名单
4. "封扫描源 IP"不建议做：40 万个随机源 IP，封了换 IP 再来，收益为零且易误封
5. 无论做不做，都该修 `executeResponse` 必抛异常的问题（补写入逻辑或摘掉按钮）

### 正常流量按小时归拢
用户方案实测对非 22 端口能省 62%（83,104 → 31,168），但对 22 端口无效
（40 万个不同 IP，每小时每组只出现一次，归拢无从下手）。
注意 `batches`（COUNT(DISTINCT timestamp)）是心跳/beacon 检测的唯一依据，
按小时归拢会把精度从 1 分钟退化到 1 小时，废掉该检测。

### 存量流量清理
用户提出"40 万条只保留近 3 天"，但实测保留 3 天只能删 11,800 条（1.3%）。
"40 万"是不同 IP 数，不是待删条数。真正大头是 716,146 条 22 端口记录，
删除不可逆，需单独授权。建议先跑只统计不删除的 SQL 确认口径。
