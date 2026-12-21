package main

import (
	"bufio"
	"context"
	"fmt"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"time"
)

// ForensicCollector Linux 深度取证：持久化、可疑进程、监听端口、文件残留、
// 账号异常、/etc/hosts 域名映射、命令历史。键名与 Python Windows 版取证报告保持一致，
// 后端/前端无需为 Linux 单独分支。
type ForensicCollector struct {
	proc  *ProcessCollector
	extra *ExtraCollector
}

func newForensicCollector(proc *ProcessCollector, extra *ExtraCollector) *ForensicCollector {
	return &ForensicCollector{proc: proc, extra: extra}
}

var forensicKeywords = []string{
	"curl ", "wget ", "bash -i", "/dev/tcp/", "nc -e", "ncat ", "socat ",
	"base64 -d", "chmod 777", "chmod +s", "history -c", "shadow", "crontab",
	"/tmp/", "/dev/shm/", "authorized_keys", "eval(", "python -c",
}

func (f *ForensicCollector) Collect(ctx context.Context) map[string]any {
	start := time.Now()
	persistence := f.linuxPersistence(ctx)
	procs := f.suspiciousProcesses()
	network := f.networkListeners()
	residue := f.fileResidue()
	accounts := f.accounts()
	softwares := []map[string]any{}
	if f.extra != nil {
		for _, sw := range f.extra.Softwares() {
			softwares = append(softwares, map[string]any{
				"name": sw.Name, "version": sw.Version, "publisher": sw.Publisher,
			})
		}
	}
	dnsCache := f.hostsCache()
	history := f.commandHistory()

	// Linux 专属维度。每一项都可能因权限/发行版差异采不到，所以统一收集 reason，
	// 由 summary.degraded 如实上报：让前端能区分"没有异常"与"没采到"，
	// 而不是两者都显示成一片空白。
	degraded := []string{}
	modules, modReason := collectKernelModules()
	if modReason != "" {
		degraded = append(degraded, "kernelModules: "+modReason)
	}
	suid, suidReason := collectSuidFiles()
	if suidReason != "" {
		degraded = append(degraded, "suidFiles: "+suidReason)
	}
	sudoers, sudoReason := collectSudoers()
	if sudoReason != "" {
		degraded = append(degraded, "sudoers: "+sudoReason)
	}
	sshCfg, sshReason := collectSSHConfig()
	if sshReason != "" {
		degraded = append(degraded, "sshConfig: "+sshReason)
	}
	failedLogins, loginReason := collectLoginFailures()
	if loginReason != "" {
		degraded = append(degraded, "loginFailures: "+loginReason)
	}
	// 命令审计的数据源也要进能力缺口清单。
	// 只在心跳里报 commandAudit 是不够的：心跳字段目前没有落库、也没有页面展示，
	// 运维在"入侵痕迹排查"页看到命令历史为空时，无从判断是"这台机器确实没执行过可疑命令"
	// 还是"根本采不到命令"。放进 degraded（前端已经渲染成能力缺口卡片）
	// 才能让这个事实出现在真正需要它的人眼前。
	// 这里直接重新探测而不复用启动时的结果：取证每小时才跑一次，代价可忽略，
	// 而中途装了 auditd 或被收回权限时，重探测能反映当前真实状态。
	if support := detectAuditSupport(); !support.Available && support.Reason != "" {
		degraded = append(degraded, "commandAudit: "+support.Reason)
	}

	// 新增维度并入 persistence：前端已按 persistence 字典渲染持久化卡片，
	// 放在这里不需要改前端契约，且语义上也确实是"驻留面"。
	persistence["kernelModules"] = modules
	persistence["suidFiles"] = suid
	persistence["sudoers"] = sudoers
	persistence["sshConfig"] = sshCfg
	persistence["loginFailures"] = failedLogins

	anomalies := 0
	countFlagged := func(items []map[string]any) {
		for _, it := range items {
			if b, _ := it["isSuspicious"].(bool); b {
				anomalies++
			}
		}
	}
	countFlagged(procs)
	countFlagged(history)
	for _, list := range persistence {
		countFlagged(list)
	}
	anomalies += len(residue)

	info := getOSInfo()
	summary := map[string]any{
		"scanTime":       isoTime(start),
		"scanDuration":   fmt.Sprintf("%.2fs", time.Since(start).Seconds()),
		"riskScore":      0,
		"foundAnomalies": anomalies,
		"osType":         "Linux",
		"osVersion":      info.OsPrettyName,
		"distroId":       info.DistroID,
	}
	if len(degraded) > 0 {
		summary["degraded"] = degraded
	}
	return map[string]any{
		"summary":     summary,
		"persistence": persistence,
		"processes":   procs,
		"network":     network,
		"fileResidue": residue,
		"accounts":    accounts,
		"patches":     []any{},
		"softwares":   softwares,
		"dnsCache":    dnsCache,
		"cmdHistory":  history,
	}
}

// linuxPersistence 收集常见持久化入口：
// crontab（/etc/crontab、/etc/cron.d/*、/var/spool/cron/*）、systemd 启用服务、
// rc.local、/etc/profile.d、ld.so.preload、authorized_keys。
func (f *ForensicCollector) linuxPersistence(ctx context.Context) map[string][]map[string]any {
	scheduled := []map[string]any{}
	riskCron := regexpCronRisk()
	cronFiles := []string{"/etc/crontab"}
	for _, pattern := range []string{"/etc/cron.d/*", "/var/spool/cron/crontabs/*", "/var/spool/cron/*"} {
		if m, _ := filepath.Glob(pattern); len(m) > 0 {
			cronFiles = append(cronFiles, m...)
		}
	}
	for _, p := range cronFiles {
		lines := readLines(p, 200)
		for _, line := range lines {
			t := strings.TrimSpace(line)
			if t == "" || strings.HasPrefix(t, "#") {
				continue
			}
			suspicious := riskCron.MatchString(t)
			scheduled = append(scheduled, map[string]any{
				"name": p, "action": truncate(t, 500), "isSuspicious": suspicious,
			})
			if len(scheduled) >= 300 {
				break
			}
		}
	}
	registry := []map[string]any{}
	if out, err := execText(10*time.Second, "systemctl", "list-unit-files", "--type=service", "--state=enabled", "--no-pager", "--no-legend"); err == nil {
		for i, line := range strings.Split(out, "\n") {
			t := strings.TrimSpace(line)
			if t == "" || i > 200 {
				continue
			}
			fields := strings.Fields(t)
			name := fields[0]
			suspicious := strings.Contains(t, "/tmp/") || strings.Contains(t, "/dev/shm/") ||
				strings.HasSuffix(name, ".service") && strings.Contains(name, "xdr") == false
			// 只看单元文件是否存在异常路径引用
			unitPath := ""
			for _, dir := range []string{"/etc/systemd/system/", "/lib/systemd/system/", "/usr/lib/systemd/system/"} {
				cand := dir + name
				if _, err := os.Stat(cand); err == nil {
					unitPath = cand
					break
				}
			}
			flag := false
			if unitPath != "" && suspicious {
				for _, l := range readLines(unitPath, 200) {
					lt := strings.ToLower(l)
					if strings.HasPrefix(strings.TrimSpace(lt), "execstart=") &&
						(strings.Contains(lt, "/tmp/") || strings.Contains(lt, "/dev/shm/") ||
							strings.Contains(lt, "curl ") || strings.Contains(lt, "wget ") ||
							strings.Contains(lt, "base64") || strings.Contains(lt, "nc ")) {
						flag = true
						break
					}
				}
			}
			registry = append(registry, map[string]any{
				"key": "systemd_service", "value": truncate(t, 300), "isSuspicious": flag,
			})
		}
	}
	wmi := []map[string]any{}
	// 启动脚本与动态库预加载
	startupChecks := []string{"/etc/rc.local", "/etc/ld.so.preload"}
	for _, d := range []string{"/etc/profile.d"} {
		if m, _ := filepath.Glob(filepath.Join(d, "*.sh")); len(m) > 0 {
			startupChecks = append(startupChecks, m...)
		}
	}
	for _, p := range startupChecks {
		if _, err := os.Stat(p); err != nil {
			continue
		}
		content := strings.TrimSpace(readFileTrim(p))
		if content == "" {
			continue
		}
		suspicious := strings.Contains(content, "/tmp/") || strings.Contains(content, "/dev/shm/") ||
			strings.Contains(content, "curl") || strings.Contains(content, "wget") || strings.Contains(content, "base64")
		wmi = append(wmi, map[string]any{
			"key": "startup_script", "path": p, "content": truncate(content, 800), "isSuspicious": suspicious,
		})
	}
	// authorized_keys
	if matches, _ := filepath.Glob("/root/.ssh/authorized_keys"); len(matches) > 0 {
		for _, p := range matches {
			for _, l := range readLines(p, 50) {
				t := strings.TrimSpace(l)
				if t == "" || strings.HasPrefix(t, "#") {
					continue
				}
				wmi = append(wmi, map[string]any{
					"key": "ssh_authorized_keys", "path": p, "content": truncate(t, 400), "isSuspicious": false,
				})
			}
		}
	}
	if homeDirs, err := filepath.Glob("/home/*/.ssh/authorized_keys"); err == nil {
		for _, p := range homeDirs {
			for _, l := range readLines(p, 20) {
				t := strings.TrimSpace(l)
				if t == "" || strings.HasPrefix(t, "#") {
					continue
				}
				wmi = append(wmi, map[string]any{
					"key": "ssh_authorized_keys", "path": p, "content": truncate(t, 400), "isSuspicious": false,
				})
			}
		}
	}
	return map[string][]map[string]any{
		"scheduledTasks": scheduled, "registry": registry, "wmiSubscriptions": wmi,
	}
}

func regexpCronRisk() *cronRiskRe {
	return &cronRiskRe{}
}

type cronRiskRe struct{}

// MatchString 检查 cron 行是否包含常见恶意投放特征
func (c *cronRiskRe) MatchString(line string) bool {
	l := strings.ToLower(line)
	for _, kw := range []string{"/tmp/", "/dev/shm/", "curl ", "wget ", "base64", "bash -i", "/dev/tcp/", "nc ", "python -c", "perl -e"} {
		if strings.Contains(l, kw) {
			return true
		}
	}
	return false
}

func readLines(path string, limit int) []string {
	f, err := os.Open(path)
	if err != nil {
		return nil
	}
	defer f.Close()
	out := []string{}
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 0, 32*1024), 512*1024)
	for sc.Scan() {
		out = append(out, sc.Text())
		if len(out) >= limit {
			break
		}
	}
	return out
}

func (f *ForensicCollector) suspiciousProcesses() []map[string]any {
	out := []map[string]any{}
	if f.proc == nil {
		return out
	}
	entries, err := f.proc.Collect()
	if err != nil {
		return out
	}
	for _, p := range entries {
		if p.PID == os.Getpid() {
			continue
		}
		cmdline := strings.ToLower(p.Cmdline)
		flagged := false
		reason := ""
		for _, kw := range forensicKeywords {
			if strings.Contains(cmdline, kw) {
				flagged = true
				reason = "cmdline 命中可疑关键词: " + strings.TrimSpace(kw)
				break
			}
		}
		if !flagged && p.Path != "" {
			if strings.HasPrefix(p.Path, "/tmp/") || strings.HasPrefix(p.Path, "/dev/shm/") || strings.HasSuffix(p.Path, " (deleted)") {
				flagged = true
				reason = "进程可执行文件位于临时目录或已被删除"
			}
		}
		if flagged {
			out = append(out, map[string]any{
				"pid": p.PID, "name": p.Name, "path": p.Path,
				"cmdline": truncate(p.Cmdline, 1000), "username": p.Username,
				"isSuspicious": true, "reason": reason,
			})
			if len(out) >= 100 {
				break
			}
		}
	}
	return out
}

func (f *ForensicCollector) networkListeners() []map[string]any {
	ports, err := CollectPorts()
	if err != nil {
		return []map[string]any{}
	}
	out := make([]map[string]any, 0, len(ports))
	for _, p := range ports {
		if p.Status != "LISTEN" && p.Status != "0A" && !strings.EqualFold(p.Status, "LISTEN") {
			// /proc/net/tcp state 0A 已在采集器映射为 LISTEN；保留全部条目以防后端按 LISTEN 过滤
		}
		out = append(out, map[string]any{
			"protocol": p.Protocol, "localAddr": p.LocalAddr, "remoteAddr": p.RemoteAddr,
			"status": p.Status, "pid": p.PID, "processName": p.ProcessName,
			"isSuspicious": false,
		})
		if len(out) >= 200 {
			break
		}
	}
	return out
}

func (f *ForensicCollector) fileResidue() []map[string]any {
	out := []map[string]any{}
	dirs := []string{"/tmp", "/var/tmp", "/dev/shm"}
	now := time.Now()
	cutoff := now.Add(-48 * time.Hour)
	suspiciousExt := map[string]bool{".sh": true, ".elf": true, ".bin": true, ".py": true, ".pl": true, ".so": true}
	for _, dir := range dirs {
		entries, err := os.ReadDir(dir)
		if err != nil {
			continue
		}
		for _, de := range entries {
			if de.IsDir() {
				continue
			}
			info, err := de.Info()
			if err != nil {
				continue
			}
			if info.ModTime().Before(cutoff) {
				continue
			}
			path := filepath.Join(dir, de.Name())
			ext := strings.ToLower(filepath.Ext(de.Name()))
			executable := info.Mode()&0111 != 0
			if !executable && !suspiciousExt[ext] {
				continue
			}
			out = append(out, map[string]any{
				"path": path, "name": de.Name(),
				"creationTime": isoTime(info.ModTime()), "size": info.Size(),
				"isSuspicious": executable,
			})
			if len(out) >= 100 {
				return out
			}
		}
	}
	return out
}

func (f *ForensicCollector) accounts() map[string]any {
	users := []map[string]any{}
	anomalies := []map[string]any{}
	uid0 := []string{}
	for _, line := range readLines("/etc/passwd", 2000) {
		t := strings.TrimSpace(line)
		if t == "" || strings.HasPrefix(t, "#") {
			continue
		}
		parts := strings.Split(t, ":")
		if len(parts) < 7 {
			continue
		}
		uid := parts[2]
		shell := parts[6]
		users = append(users, map[string]any{
			"Name": parts[0], "Uid": parts[2], "Gid": parts[3], "Home": parts[5], "Shell": shell, "Enabled": true,
		})
		if uid == "0" {
			uid0 = append(uid0, parts[0])
		}
		if uid != "0" && shell != "/sbin/nologin" && shell != "/usr/sbin/nologin" && shell != "/bin/false" && shell != "/usr/bin/false" && shell != "" {
			// 普通用户带登录 shell 仅记录，不直接判异常
		}
	}
	if len(uid0) > 1 {
		sort.Strings(uid0)
		anomalies = append(anomalies, map[string]any{
			"type": "MULTIPLE_UID0", "detail": "存在多个 UID=0 账号: " + strings.Join(uid0, ","),
		})
	}
	// 空口令账号（/etc/shadow 第二字段为空，需 root 可读）
	for _, line := range readLines("/etc/shadow", 2000) {
		parts := strings.Split(strings.TrimSpace(line), ":")
		if len(parts) < 2 {
			continue
		}
		if parts[1] == "" {
			anomalies = append(anomalies, map[string]any{"type": "EMPTY_PASSWORD", "detail": "账号 " + parts[0] + " 口令为空"})
		}
	}
	// 有密码可登录的异常 root 类账户
	return map[string]any{"users": users, "anomalies": anomalies}
}

func (f *ForensicCollector) hostsCache() []map[string]any {
	out := []map[string]any{}
	for _, line := range readLines("/etc/hosts", 500) {
		t := strings.TrimSpace(line)
		if t == "" || strings.HasPrefix(t, "#") {
			continue
		}
		if idx := strings.Index(t, "#"); idx >= 0 {
			t = strings.TrimSpace(t[:idx])
		}
		fields := strings.Fields(t)
		if len(fields) < 2 {
			continue
		}
		out = append(out, map[string]any{"Entry": fields[1], "Data": fields[0]})
		if len(out) >= 50 {
			break
		}
	}
	return out
}

func (f *ForensicCollector) commandHistory() []map[string]any {
	out := []map[string]any{}
	paths := []string{"/root/.bash_history"}
	if homes, err := filepath.Glob("/home/*/.bash_history"); err == nil {
		paths = append(paths, homes...)
	}
	risk := &cronRiskRe{}
	for _, p := range paths {
		lines := readLines(p, 2000)
		start := 0
		if len(lines) > 100 {
			start = len(lines) - 100
		}
		for _, l := range lines[start:] {
			t := strings.TrimSpace(l)
			if t == "" {
				continue
			}
			out = append(out, map[string]any{
				"cmd": truncate(t, 500), "source": p, "isSuspicious": risk.MatchString(t),
			})
		}
		if len(out) >= 200 {
			break
		}
	}
	return out
}

// complianceCheck Linux 合规项（与 Python 探针键名一致）
func complianceCheck(ctx context.Context) (status string, score int, items []map[string]any) {
	items = []map[string]any{}
	mk := func(key, name, st, msg string) map[string]any {
		return map[string]any{"key": key, "name": name, "status": st, "message": msg}
	}
	// 1. 口令复杂度 pwquality.conf
	pwPath := "/etc/security/pwquality.conf"
	if b, err := os.ReadFile(pwPath); err == nil {
		text := string(b)
		activeMinlen := false
		for _, line := range strings.Split(text, "\n") {
			t := strings.TrimSpace(line)
			if strings.HasPrefix(t, "#") {
				continue
			}
			if strings.HasPrefix(strings.ReplaceAll(t, " ", ""), "minlen=") || strings.HasPrefix(strings.ReplaceAll(t, "\t", ""), "minlen") {
				activeMinlen = true
			}
		}
		if activeMinlen {
			items = append(items, mk("PASSWORD_COMPLEXITY", "口令复杂度策略", "PASS", "已配置最小长度"))
		} else if strings.Contains(text, "minlen") {
			items = append(items, mk("PASSWORD_COMPLEXITY", "口令复杂度策略", "PASS", "已配置最小长度（可能被注释，请人工确认）"))
		} else {
			items = append(items, mk("PASSWORD_COMPLEXITY", "口令复杂度策略", "FAIL", "未配置口令最小长度"))
		}
	} else {
		items = append(items, mk("PASSWORD_COMPLEXITY", "口令复杂度策略", "WARNING", "未找到 pwquality.conf"))
	}
	// 2. auditd 运行状态
	if out, err := execText(10*time.Second, "systemctl", "is-active", "auditd"); err == nil {
		st := strings.TrimSpace(out)
		if st == "active" {
			items = append(items, mk("AUDIT_PROCESS", "审核进程创建", "PASS", "auditd 状态: active"))
		} else {
			items = append(items, mk("AUDIT_PROCESS", "审核进程创建", "FAIL", "auditd 状态: "+st))
		}
	} else {
		// 无 systemd（容器/精简系统）：尝试看进程与日志
		if pid := findAuditd(); pid > 0 {
			items = append(items, mk("AUDIT_PROCESS", "审核进程创建", "PASS", "auditd 进程存在"))
		} else {
			items = append(items, mk("AUDIT_PROCESS", "审核进程创建", "WARNING", "无法查询 auditd 状态"))
		}
	}
	failed, warned, passed := 0, 0, 0
	for _, it := range items {
		switch it["status"] {
		case "FAIL":
			failed++
		case "WARNING":
			warned++
		case "PASS":
			passed++
		}
	}
	if failed > 0 {
		status = "FAIL"
	} else if warned > 0 {
		status = "WARNING"
	} else {
		status = "PASS"
	}
	if len(items) > 0 {
		score = passed * 100 / len(items)
	}
	return
}

func findAuditd() int {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return 0
	}
	for _, de := range entries {
		if !de.IsDir() {
			continue
		}
		pid := de.Name()
		for _, c := range pid {
			if c < '0' || c > '9' {
				pid = ""
				break
			}
		}
		if pid == "" {
			continue
		}
		if readFileTrim("/proc/"+pid+"/comm") == "auditd" {
			return 1
		}
	}
	return 0
}
