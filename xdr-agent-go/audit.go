package main

import (
	"context"
	"encoding/hex"
	"io"
	"log"
	"os"
	"os/exec"
	"path/filepath"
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

// ensureAuditRules 部署 execve 审计规则（需 root）。规则缺失时只提示，不阻断启动。
func ensureAuditRules(logger *log.Logger) {
	if os.Geteuid() != 0 {
		logger.Printf("非 root 运行，跳过 auditd execve 规则部署")
		return
	}
	rulesDir := "/etc/audit/rules.d"
	if st, err := os.Stat(rulesDir); err != nil || !st.IsDir() {
		logger.Printf("未找到 %s，跳过 auditd 规则部署（命令审计将依赖系统已有规则）", rulesDir)
		return
	}
	path := filepath.Join(rulesDir, "60-xdr.rules")
	content := "# Managed by XDR Agent: record execve for command audit\n" +
		"-a always,exit -F arch=b64 -S execve -F key=xdr_exec\n"
	if _, err := os.Stat(path); err == nil {
		return
	}
	if err := os.WriteFile(path, []byte(content), 0600); err != nil {
		logger.Printf("写入 audit 规则失败: %v", err)
		return
	}
	if err := exec.Command("augenrules", "--load").Run(); err != nil {
		if err2 := exec.Command("auditctl", "-R", path).Run(); err2 != nil {
			logger.Printf("加载 audit 规则失败: augenrules=%v auditctl=%v", err, err2)
			return
		}
	}
	logger.Printf("已部署 auditd execve 规则: %s", path)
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
	return map[string]any{
		"active": m.logPath, "eventsSeen": m.eventsSeen,
		"policyRules": len(m.policyRules), "blocked": m.blockedCount,
		"lastError": m.lastErr,
	}
}
