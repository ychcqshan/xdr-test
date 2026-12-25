package main

import (
	"context"
	"encoding/hex"
	"io"
	"log"
	"os"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

type commandRule struct {
	ID      string
	Name    string
	Level   string
	Mitre   string
	Action  string
	Pattern *regexp.Regexp
}

var levelOrder = map[string]int{"LOW": 1, "MEDIUM": 2, "HIGH": 3, "CRITICAL": 4}

type builtinRuleDef struct {
	id, name, level, mitre, pattern string
}

var builtinRuleDefs = []builtinRuleDef{
	{"LINUX-REVERSE-SHELL", "反弹 Shell 命令特征", "CRITICAL", "T1059.004", `(?i)(bash\s+-i\s+>&\s*/dev/tcp/|/dev/tcp/\d|nc(\.\w+)?\s+.*-e\s+(/bin/)?(ba)?sh|socat\s+.*exec:)`},
	{"LINUX-DOWNLOAD-EXEC", "下载即执行（curl/wget 管道 shell）", "HIGH", "T1105", `(?i)(curl|wget)\s+[^\n|;]+\|\s*(sudo\s+)?(ba|z|k)?sh\b`},
	{"LINUX-BASE64-EXEC", "Base64 解码后执行", "HIGH", "T1140", `(?i)base64\s+(-d|--decode)[^\n|;]*\|\s*(ba|z|k)?sh\b`},
	{"LINUX-CRONTAB-PERSIST", "篡改计划任务持久化", "HIGH", "T1053.003", `(?i)(crontab\s+.*(/tmp/|/var/tmp/|/dev/shm/)|\becho\s+.*>>\s*/var/spool/cron|>\s*/etc/cron)`},
	{"LINUX-HISTORY-CLEAR", "清除命令历史", "HIGH", "T1070.003", `(?i)(history\s+-c|>\s*~?/\.bash_history|unset\s+HISTFILE|export\s+HISTFILE=/dev/null)`},
	{"LINUX-PERSIST-RC", "修改启动脚本", "HIGH", "T1543.002", `(?i)(>>?\s*/etc/rc\.local|>\s*/etc/ld\.so\.preload|>>?\s*/etc/profile\.d/)`},
	{"LINUX-SUID", "设置 SUID 权限", "MEDIUM", "T1548.001", `(?i)chmod\s+([0-7]*4[0-7]{3}|u\+s)\s+`},
	{"LINUX-SHADOW-READ", "读取影子口令文件", "HIGH", "T1003.008", `(?i)(cat|cp|strings|base64)\s+[^\n]*/etc/shadow`},
	{"LINUX-SSH-AUTHKEYS", "写入 SSH 免密公钥", "HIGH", "T1098.004", `(?i)>>?\s*[^\n]*\.ssh/authorized_keys`},
}

type AuditMonitor struct {
	comm          *Comm
	logger        *log.Logger
	minLevel      string
	builtin       []*commandRule
	policyRules   []commandRule
	logPath       string
	support       AuditSupport
	mu            sync.Mutex
	dedup         map[string]time.Time
	lastPolicyVer any
	blockedCount  int
	eventsSeen    int
	lastErr       string
}

func newAuditMonitor(comm *Comm, logger *log.Logger) *AuditMonitor {
	m := &AuditMonitor{
		comm: comm, logger: logger, minLevel: "HIGH",
		logPath: "/var/log/audit/audit.log", dedup: map[string]time.Time{},
	}
	for _, d := range builtinRuleDefs {
		re, err := regexp.Compile(d.pattern)
		if err != nil {
			logger.Printf("警告：内置命令规则 %s 正则非法: %v", d.id, err)
			continue
		}
		m.builtin = append(m.builtin, &commandRule{ID: d.id, Name: d.name, Level: d.level, Mitre: d.mitre, Action: "ALERT", Pattern: re})
	}
	return m
}

// SetSupport 记录探测结果并切换到实际可读的日志路径。
func (m *AuditMonitor) SetSupport(s AuditSupport) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.support = s
	if s.LogPath != "" {
		m.logPath = s.LogPath
	}
}

func (m *AuditMonitor) applyPolicy(content map[string]any) {
	commands, _ := content["commands"].(map[string]any)
	if commands == nil {
		return
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if lv, ok := commands["minLevel"].(string); ok {
		if _, valid := levelOrder[strings.ToUpper(lv)]; valid {
			m.minLevel = strings.ToUpper(lv)
		}
	}
	rawRules, _ := commands["rules"].([]any)
	compiled := make([]commandRule, 0, len(rawRules))
	for _, raw := range rawRules {
		rm, ok := raw.(map[string]any)
		if !ok {
			continue
		}
		pattern, _ := rm["pattern"].(string)
		if pattern == "" {
			continue
		}
		level := "HIGH"
		for _, k := range []string{"severity", "level"} {
			if s, ok := rm[k].(string); ok && levelOrder[strings.ToUpper(s)] > 0 {
				level = strings.ToUpper(s)
			}
		}
		action := "ALERT"
		if s, _ := rm["action"].(string); strings.EqualFold(s, "BLOCK") {
			action = "BLOCK"
		}
		name := pattern
		if s, ok := rm["name"].(string); ok && s != "" {
			name = s
		}
		re, err := regexp.Compile("(?i)" + pattern)
		if err != nil {
			m.logger.Printf("策略命令规则正则非法，已跳过: %s (%v)", pattern, err)
			continue
		}
		compiled = append(compiled, commandRule{ID: "POLICY-" + name, Name: name, Level: level, Action: action, Pattern: re})
	}
	m.policyRules = compiled
	m.logger.Printf("已应用策略命令规则 %d 条，上报等级阈值 %s", len(compiled), m.minLevel)
}

func (m *AuditMonitor) evaluate(cmd string) *commandRule {
	m.mu.Lock()
	minLevel := m.minLevel
	policy := append([]commandRule(nil), m.policyRules...)
	m.mu.Unlock()
	var best *commandRule
	pick := func(r *commandRule) {
		if r == nil {
			return
		}
		if best == nil || levelOrder[r.Level] > levelOrder[best.Level] ||
			(levelOrder[r.Level] == levelOrder[best.Level] && r.Action == "BLOCK") {
			best = r
		}
	}
	for _, r := range m.builtin {
		if r.Pattern.MatchString(cmd) {
			pick(r)
		}
	}
	for i := range policy {
		if policy[i].Pattern.MatchString(cmd) {
			pick(&policy[i])
		}
	}
	if best == nil {
		return nil
	}
	// BLOCK 命中必须上报；普通命中低于阈值则忽略
	if best.Action != "BLOCK" && levelOrder[best.Level] < levelOrder[minLevel] {
		return nil
	}
	return best
}

func (m *AuditMonitor) isDuplicate(key string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := time.Now()
	if last, ok := m.dedup[key]; ok && now.Sub(last) < 60*time.Second {
		return true
	}
	m.dedup[key] = now
	if len(m.dedup) > 500 {
		for k, t := range m.dedup {
			if now.Sub(t) > 60*time.Second {
				delete(m.dedup, k)
			}
		}
	}
	return false
}

func (m *AuditMonitor) processCommand(ctx context.Context, source, cmd string, pid int) {
	if cmd == "" {
		return
	}
	rule := m.evaluate(cmd)
	if rule == nil {
		return
	}
	if m.isDuplicate(source + "|" + cmd) {
		return
	}
	blocked := false
	if rule.Action == "BLOCK" && pid > 0 {
		if err := syscall.Kill(pid, syscall.SIGKILL); err == nil {
			blocked = true
			m.mu.Lock()
			m.blockedCount++
			m.mu.Unlock()
		}
	}
	alert := map[string]any{
		"type": "COMMAND_EXEC", "source": source, "cmd": truncate(cmd, 2000),
		"severity": rule.Level, "rule_id": rule.ID, "rule_name": rule.Name,
		"mitre": rule.Mitre, "action": rule.Action, "blocked": blocked,
		"timestamp": isoTime(time.Now()), "pid": pid,
	}
	m.ctxSendAlert(ctx, alert)
}

func (m *AuditMonitor) ctxSendAlert(ctx context.Context, alert map[string]any) {
	m.logger.Printf("检测到风险事件[%v]: %v %v", alert["severity"], alert["type"], alert["rule_name"])
	m.comm.SendEvent(ctx, "ALERT", alert, "HIGH")
}

var auditArgRe = regexp.MustCompile(`a(\d+)=("([^"]*)"|(\S+))`)
var auditPidRe = regexp.MustCompile(`\bpid=(\d+)`)

func parseAuditExecve(line string) (string, int) {
	if !strings.Contains(line, "type=EXECVE") && !strings.Contains(line, "type=PROCTITLE") {
		return "", 0
	}
	pid := 0
	if mm := auditPidRe.FindStringSubmatch(line); len(mm) == 2 {
		pid, _ = strconv.Atoi(mm[1])
	}
	if strings.Contains(line, "type=PROCTITLE") {
		// proctitle 是十六进制编码的 NUL 分隔命令行，作为 EXECVE 缺失时的兜底
		if idx := strings.Index(line, "proctitle="); idx >= 0 {
			val := strings.TrimSpace(line[idx+len("proctitle="):])
			if decoded, err := hex.DecodeString(val); err == nil {
				cmd := strings.ReplaceAll(strings.TrimRight(string(decoded), "\x00"), "\x00", " ")
				return strings.TrimSpace(cmd), pid
			}
		}
		return "", pid
	}
	matches := auditArgRe.FindAllStringSubmatch(line, -1)
	if len(matches) == 0 {
		return "", pid
	}
	type arg struct {
		idx int
		val string
	}
	args := make([]arg, 0, len(matches))
	for _, mm := range matches {
		idx, _ := strconv.Atoi(mm[1])
		val := mm[3]
		if val == "" && len(mm) > 4 {
			val = mm[4]
		}
		if strings.HasPrefix(val, "0x") {
			if dec, err := hex.DecodeString(val[2:]); err == nil {
				val = string(dec)
			}
		}
		args = append(args, arg{idx, val})
	}
	sort.Slice(args, func(i, j int) bool { return args[i].idx < args[j].idx })
	parts := make([]string, 0, len(args))
	for _, a := range args {
		parts = append(parts, a.val)
	}
	return strings.Join(parts, " "), pid
}

// AuditSupport 描述 auditd 的可用性探测结果。
//
// 设计原则（用户决策）：**自适应，不强制、不修改系统配置**。
// 因此这里只做探测，绝不写 /etc/audit/rules.d 下的任何文件、不调用 auditctl/augenrules、
// 不重启 auditd。理由很实际：
//   - 客户生产服务器上改审计配置属于变更，需要走审批；探针静默改 = 越权；
//   - 已有审计规则的机器上再叠加一条 execve 规则会放大日志量，可能打满磁盘；
//   - 部分加固过的系统 auditd 处于 immutable 模式（-e 2），写入必然失败并留下噪声日志。
//
// 探针的定位是"消费已有审计数据"，没有就退化为 /proc 轮询 + 事后取证，
// 并把降级原因如实上报，让运维在页面上看到"为什么这里没有命令行"。
type AuditSupport struct {
	Available bool   `json:"available"`
	LogPath   string `json:"logPath,omitempty"`
	Mode      string `json:"mode"` // auditd / rsyslog / none
	Reason    string `json:"reason,omitempty"`
}

// auditLogCandidates 覆盖两种常见落盘位置：
//   - auditd 默认 /var/log/audit/audit.log
//   - 部分发行版把审计事件并入 syslog（/var/log/secure、/var/log/messages）
var auditLogCandidates = []string{
	"/var/log/audit/audit.log",
	"/var/log/audit/audit.log.1",
}

// detectAuditSupport 探测能否拿到 execve 审计流，不修改任何系统状态。
func detectAuditSupport() AuditSupport {
	for _, p := range auditLogCandidates {
		st, err := os.Stat(p)
		if err != nil {
			continue
		}
		// 可读才算可用：文件存在但 0600 且探针非 root 时，尾随会一直失败，
		// 那种情况应当明确告知"权限不足"，而不是显示"已启用审计"却一条都读不到。
		f, err := os.Open(p)
		if err != nil {
			return AuditSupport{Available: false, LogPath: p, Mode: "none",
				Reason: p + " 存在但不可读（探针非 root 或权限受限），无法获取命令行审计"}
		}
		f.Close()
		if st.Size() == 0 {
			// 空文件常见于：auditd 刚启动、规则尚未命中、或规则被 immutable 锁死。
			// 仍算可用（后续会追加），但要提示"当前无数据"这一事实。
			return AuditSupport{Available: true, LogPath: p, Mode: "auditd",
				Reason: "audit.log 当前为空，可能尚未配置 execve 审计规则"}
		}
		return AuditSupport{Available: true, LogPath: p, Mode: "auditd"}
	}
	if findAuditd() > 0 {
		return AuditSupport{Available: false, Mode: "auditd",
			Reason: "auditd 进程在运行但未找到可读的 audit.log"}
	}
	return AuditSupport{Available: false, Mode: "none",
		Reason: "系统未启用 auditd；命令行审计退化为 /proc 轮询（仅能看到存活进程的 cmdline，看不到已退出进程）"}
}

// ---------- /proc 轮询兜底 ----------

// procScanSeen 记录已判定过的 (pid, cmdline) 组合，避免同一进程每轮重复告警。
// 键里带 pid 是必要的：同一套命令被不同进程执行是两次独立行为。
type procScanState struct {
	mu   sync.Mutex
	seen map[string]bool
}

var procScan = &procScanState{seen: map[string]bool{}}

// ScanProcOnce 用 /proc 轮询做一次命令审计，用于 auditd 不可用时的降级路径。
//
// 这是**唯一**能在没有 auditd 的机器上看到"进程带了什么参数"的办法：
// ps/netstat 只给进程名，而绝大多数恶意行为都藏在参数里
// （python -c '...'、base64 -d | sh、curl xxx | bash）。
// 局限必须承认：只在进程存活期间可见，短命进程会漏——这正是降级的代价，
// 所以降级原因会通过 heartbeat 的 auditd 状态上报，由前端如实展示。
func (m *AuditMonitor) ScanProcOnce(ctx context.Context, proc *ProcessCollector) {
	if proc == nil {
		return
	}
	entries, err := proc.Collect()
	if err != nil {
		m.mu.Lock()
		m.lastErr = err.Error()
		m.mu.Unlock()
		return
	}
	m.ScanProcEntries(ctx, entries)
}

// ScanProcEntries 对一份已采集好的进程列表做命令审计。
//
// 与 ScanProcOnce 分开是为了让调用方能**只采集一次 /proc** 同时喂给命令审计与进程链检测：
// 两次 Collect() 会在两次之间插入进程生灭，导致两条链路看到互不一致的进程快照
// （实际影响是链检测看到父进程、命令审计看不到子进程，表现为随机漏报）。
func (m *AuditMonitor) ScanProcEntries(ctx context.Context, entries []processEntry) {
	alive := make(map[string]bool, len(entries))
	procScan.mu.Lock()
	defer procScan.mu.Unlock()
	for _, p := range entries {
		if p.Cmdline == "" || p.PID == os.Getpid() {
			continue
		}
		// 键用 pid+cmdline：同一进程命令行不变时只判一次
		key := strconv.Itoa(p.PID) + "|" + p.Cmdline
		alive[key] = true
		if procScan.seen[key] {
			continue
		}
		procScan.seen[key] = true
		m.mu.Lock()
		m.eventsSeen++
		m.mu.Unlock()
		m.processCommand(ctx, "LINUX_PROC", p.Cmdline, p.PID)
	}
	// 清理已退出进程的键，防止 map 无限增长（长时间运行必然泄漏）
	if len(procScan.seen) > 4000 {
		for k := range procScan.seen {
			if !alive[k] {
				delete(procScan.seen, k)
			}
		}
	}
}

// Run 尾随 audit.log：轮转/截断/重建时自动重开，避免读旧 inode 静默停采
func (m *AuditMonitor) Run(ctx context.Context) {
	m.logger.Printf("已启动 auditd 命令审计监听: %s", m.logPath)
	var file *os.File
	var offset int64
	var inode uint64
	var partial string

	openFile := func() {
		f, err := os.Open(m.logPath)
		if err != nil {
			return
		}
		st, err := f.Stat()
		if err != nil {
			f.Close()
			return
		}
		if sys, ok := st.Sys().(*syscall.Stat_t); ok {
			inode = sys.Ino
		}
		file = f
		offset = 0
		partial = ""
		m.logger.Printf("开始跟踪 %s (inode=%d, size=%d)", m.logPath, inode, st.Size())
	}
	closeFile := func() {
		if file != nil {
			file.Close()
			file = nil
		}
	}
	defer closeFile()

	ticker := time.NewTicker(300 * time.Millisecond)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		st, err := os.Stat(m.logPath)
		if err != nil {
			continue
		}
		var curInode uint64
		if sys, ok := st.Sys().(*syscall.Stat_t); ok {
			curInode = sys.Ino
		}
		if file == nil || curInode != inode || st.Size() < offset {
			closeFile()
			openFile()
			if file == nil {
				continue
			}
		}
		if st.Size() == offset {
			continue
		}
		buf := make([]byte, st.Size()-offset)
		if _, err := file.Seek(offset, 0); err != nil {
			closeFile()
			continue
		}
		n, err := file.Read(buf)
		if n > 0 {
			offset += int64(n)
			chunk := partial + string(buf[:n])
			lines := strings.Split(chunk, "\n")
			partial = lines[len(lines)-1]
			for _, line := range lines[:len(lines)-1] {
				if !strings.Contains(line, "type=EXECVE") && !strings.Contains(line, "type=PROCTITLE") {
					continue
				}
				cmd, pid := parseAuditExecve(line)
				if cmd == "" {
					continue
				}
				m.mu.Lock()
				m.eventsSeen++
				m.mu.Unlock()
				m.processCommand(ctx, "LINUX_AUDITD", cmd, pid)
			}
			if len(partial) > 1024*1024 {
				partial = ""
			}
		}
		if err != nil && err != io.EOF {
			m.mu.Lock()
			m.lastErr = err.Error()
			m.mu.Unlock()
			closeFile()
		}
	}
}

func (m *AuditMonitor) Status() map[string]any {
	m.mu.Lock()
	defer m.mu.Unlock()
	// active 必须反映"当前真正在读什么"：
	//   - auditd 可用时是日志文件路径（正在尾随）；
	//   - 降级时是 "proc"，表示命令来自 /proc 轮询。
	// 原实现无条件填 m.logPath，即使从未尾随过（降级路径下根本没有打开那个文件），
	// 心跳里就会出现"active=/var/log/audit/audit.log"而机器上该文件不存在的情况。
	// 运维看到这个字段第一反应是"审计日志接上了、但没数据"，会往审计规则方向排查，
	// 而真实原因是根本没有 auditd —— 一个字段的语义错误能把人带偏一整天。
	active := m.logPath
	if m.support.Mode != "" && !m.support.Available {
		active = "proc"
	}
	out := map[string]any{
		"active": active, "eventsSeen": m.eventsSeen,
		"policyRules": len(m.policyRules), "blocked": m.blockedCount,
		"lastError": m.lastErr,
	}
	if m.support.Mode != "" {
		out["mode"] = m.support.Mode
		out["available"] = m.support.Available
		if m.support.Reason != "" {
			out["degradedReason"] = m.support.Reason
		}
	}
	return out
}
