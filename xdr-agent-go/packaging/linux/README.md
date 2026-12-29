# XDR Linux / 银河麒麟终端探针（Go 版）

Windows 终端继续使用 Python 探针（`xdr-agent/`）；Linux 与银河麒麟终端使用本 Go 探针。
零第三方依赖（仅 Go 标准库），支持 `x86_64`、`arm64`、`loongarch64` 三种架构交叉编译，产物为静态 ELF。

## 构建

```bash
cd xdr-agent-go
CGO_ENABLED=0 GOOS=linux GOARCH=amd64  go build -trimpath -ldflags "-s -w" -o dist/xdr-agent-linux-amd64 .
CGO_ENABLED=0 GOOS=linux GOARCH=arm64  go build -trimpath -ldflags "-s -w" -o dist/xdr-agent-linux-arm64 .
CGO_ENABLED=0 GOOS=linux GOARCH=loong64 go build -trimpath -ldflags "-s -w" -o dist/xdr-agent-linux-loong64 .
```

> 交叉编译后请用 `file dist/xdr-agent-linux-*` 确认均为 ELF，再连同
> `packaging/linux/install.sh`、`packaging/linux/xdr-agent.service`、`config.yaml` 一起分发。

## 安装

```bash
sudo ./install.sh http://<服务端地址>
```

安装脚本会：
1. 按 `uname -m` 选择对应架构二进制，安装到 `/opt/xdr-agent/xdr-agent`（保留已有配置与 `.agent_token`）；
2. 生成或更新 `/opt/xdr-agent/config.yaml`（仅替换 `server_url` 行）；
3. 安装并启动 `xdr-agent.service`（systemd，`Restart=always`）；
4. 最后执行 `--doctor` 输出自检 JSON。

> 包内 `config.yaml` 预填的 `http://change-me.invalid:8000` 是**占位值**
> （`.invalid` 是 RFC 2606 保留域名，永远解析不了）。装到终端上时把真实地址
> 作为第一个参数传给 `install.sh` 即可，不传就沿用占位值、终端会注册失败。

## 修改服务器地址（装好之后）

内网现场通常没有 Python，不能重打包，只能改终端上的配置文件。

```bash
# 方式一：重跑 install.sh 带上新地址，最省事，也最不会出错
sudo ./install.sh http://192.168.1.20:8000

# 方式二：直接编辑配置（三件事必须都做到）
sudo vi /opt/xdr-agent/config.yaml     # 改 agent.server_url，必须是 http:// 或 https:// 开头
sudo systemctl restart xdr-agent       # 不重启不生效：配置只在进程启动时读一次
sudo /opt/xdr-agent/xdr-agent --doctor # 确认 serverUrl 已是新值
```

用 `systemctl show xdr-agent -p Environment` 可确认是否有环境变量覆盖了配置文件
（`XDR_SERVER_URL`、`XDR_ENROLL_SECRET` 的优先级高于 `config.yaml`；
但注意 **Go 探针只读取 `XDR_ENROLL_SECRET`，不读 `XDR_SERVER_URL`**，
所以地址只能改文件或重跑 `install.sh`）。

## 运行与排障

```bash
systemctl status xdr-agent
journalctl -u xdr-agent -n 100 --no-pager
/opt/xdr-agent/xdr-agent --doctor     # 配置/系统识别/能力/缓存/令牌自检，不发网络请求
/opt/xdr-agent/xdr-agent --version
tail -f /opt/xdr-agent/logs/agent.log
```

- 单实例：`/opt/xdr-agent/agent.lock` 使用 `flock` 独占，重复启动会直接退出并记日志。
- **开机自启**：`install.sh` 会 `systemctl enable xdr-agent`（`WantedBy=multi-user.target`），
  并写 `Restart=always` + `RestartSec=5`——进程崩溃或被杀，5 秒后自动拉起。
  查状态：`systemctl is-enabled xdr-agent`（应为 `enabled`）、`systemctl is-active xdr-agent`（应为 `active`）。
  手动开关：`systemctl enable|disable xdr-agent`。**无 systemd 的极简系统不会自启**，
  安装脚本会打印提示，需自行用 `rc.local`/`supervisord` 托管。
- **日志轮转**：写入 `/opt/xdr-agent/logs/agent.log`，按大小滚动（默认 10MB × 5 份，
  合计约 60MB，与 Windows 版 Python 探针一致）。备份为 `agent.log.1` ~ `agent.log.5`。
  调整见 `config.yaml` 的 `logging.max_bytes` / `logging.backup_count`。
  注意：轮转是**进程内**实现的，不依赖系统 `logrotate`；若你另外配了 logrotate，
  请只做 `copytruncate`，别用默认的 create 模式——否则探针会继续写被改名后的 inode。
- 流量采集需要 `CAP_NET_RAW`（建议以 root 运行，unit 已配置 `User=root`）；无权限时心跳 `capabilities.traffic=false`、
  `collectorStatus.TRAFFIC.status=degraded` 并有 `reason`，进程/端口/主机等其它采集不受影响。
- 命令审计：启动时若以 root 运行且存在 `/etc/audit/rules.d`，会自动写入 `60-xdr.rules`（execve 审计）并 `augenrules --load`；
  规则已存在不重复写。命中策略 `action=BLOCK` 的命令规则会 `SIGKILL` 对应 PID 并上报。
- 离线补传：失败事件写入 `/opt/xdr-agent/event_queue.ndjson`（`flock` + 原子替换，按 `cache_days`/`cache_max_mb`/`cache_max_rows` 裁剪），
  `comm.flush_interval` 周期补传；令牌过期（401）自动重新注册后重试一次。
- Linux 不支持 USB 存储管控（策略中的 `usb` 字段会被忽略并记日志），心跳 `capabilities.usbControl=false`。

## 与 Python 探针的事件口径

| 事件 `eventType` | 来源 | 说明 |
| --- | --- | --- |
| `PROCESS` | `/proc/<pid>/stat`、cmdline、exe | 增量上报，键 `pid\|name\|createTime` |
| `NETWORK` | `/proc/net/tcp{,6}`、`udp{,6}` + fd inode 反查 | 增量上报，键 `protocol\|localAddr\|remoteAddr\|pid` |
| `HOST` | cpuinfo、meminfo、mounts+statfs | 全量上报 |
| `TRAFFIC` / `DNS` | AF_PACKET 原始套接字（IPv4/IPv6，DNS 53 查询） | 周期增量聚合，单秒最多解析 2 万包 |
| `SOFTWARE` | dpkg-query / rpm -qa 双路 | 增量上报，键 `name\|version` |
| `USB` | `/sys/bus/usb/devices` + 本地历史 `cache/usb_history.json` | 增量上报，键 `deviceId` |
| `LOGIN` | `/var/log/wtmp` 解析（失败降级 `last -F -w`） | 增量上报，键 `userName\|loginTime` |
| `ALERT` | auditd 尾随 + 内置命令规则 + 策略规则 | 命中较高级别优先，`BLOCK` 会杀进程 |
| `INTRUSION_REPORT` | 持久化、可疑进程、监听端口、文件残留、账号、hosts、历史命令 | 定时与 `INTRUSION_SCAN` 指令触发 |

合规结果走 `POST /api/v1/compliance/results`，每 6 小时（`compliance.interval`）一次，当前 Linux 项为
`PASSWORD_COMPLEXITY`（pwquality.conf）与 `AUDIT_PROCESS`（auditd 状态）。
