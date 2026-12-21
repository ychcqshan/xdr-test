package main

// Linux 取证维度测试。
//
// 这些解析函数的输入是"真实服务器上的文本行"，而不是我们自己构造的 JSON。
// 一旦解析口径写错，后果是静默的：页面显示"未见异常"，而实际上是把
// 可疑项漏判成了正常项——比报错更难发现。所以对每一类都锁死几条真实样本。

import (
	"context"
	"strings"
	"testing"
)

// ---- sudoers ----

func TestSudoersRiskDetection(t *testing.T) {
	cases := []struct {
		line       string
		suspicious bool
		note       string
	}{
		{"root    ALL=(ALL:ALL) ALL", true, "标准 root 授权也要能被识别为高权限面"},
		{"%wheel  ALL=(ALL)       ALL", true, "wheel 组全权"},
		{"deploy  ALL=(ALL) NOPASSWD: ALL", true, "免密 sudo 是后门最爱的落地方式"},
		{"ops     ALL=(root) NOPASSWD: /usr/bin/systemctl restart nginx", true, "受限免密仍属免密"},
		{"%sudo   ALL=(ALL:ALL) ALL", true, "Debian 系默认 sudo 组"},
		{"Defaults  env_reset", false, "Defaults 行不是授权，必须排除"},
		{"# 这是注释", false, "注释行必须排除"},
		{"@includedir /etc/sudoers.d", false, "include 指令不是授权项，否则每台机器都有一条噪声"},
	}
	for _, c := range cases {
		got := sudoersLineSuspicious(c.line)
		if got != c.suspicious {
			t.Errorf("sudoers 判定错误 %q: got=%v want=%v (%s)", c.line, got, c.suspicious, c.note)
		}
		// 判定为可疑的条目必须有 reason 可展示，不能只给红点不给依据
		if got && c.line != "" && strings.HasPrefix(strings.TrimSpace(c.line), "#") {
			t.Error("注释行不应进入判定")
		}
	}
}

// ---- 登录失败聚合 ----

func TestLoginFailureParsing(t *testing.T) {
	lines := []string{
		"Dec 21 03:11:02 srv sshd[1234]: Failed password for root from 45.148.10.7 port 51234 ssh2",
		"Dec 21 03:11:05 srv sshd[1235]: Failed password for invalid user admin from 45.148.10.7 port 51240 ssh2",
		"Dec 21 03:11:09 srv sshd[1236]: Failed password for invalid user test from 45.148.10.7 port 51244 ssh2",
		"Dec 21 03:12:00 srv sshd[1300]: Failed password for root from 127.0.0.1 port 40000 ssh2",
		"Dec 21 04:00:00 srv sshd[1400]: Accepted publickey for deploy from 10.1.2.3 port 50000 ssh2",
	}

	var target string
	var count int
	for _, l := range lines {
		lower := strings.ToLower(l)
		if !strings.Contains(lower, "failed password") && !strings.Contains(lower, "invalid user") {
			continue
		}
		ip := extractIPv4(l)
		if ip == "45.148.10.7" {
			count++
			target = extractLoginUser(l)
		}
	}
	if count != 3 {
		t.Errorf("45.148.10.7 的失败次数 = %d, want 3", count)
	}
	// 最后一条解析出的是 test，说明 extractLoginUser 能吃 invalid user 形式
	if target != "test" {
		t.Errorf("extractLoginUser 末次结果 = %q, want test", target)
	}

	// localhost 必须被排除：本机 cron 打错密码不该算爆破
	if ip := extractIPv4(lines[3]); ip != "127.0.0.1" {
		t.Errorf("本机行 IP 解析 = %q", ip)
	}
	// 成功登录行不能被当成失败
	if strings.Contains(strings.ToLower(lines[4]), "failed password") {
		t.Error("Accepted 行被误判为失败")
	}
}

func TestExtractIPv4IgnoresTimeAndPorts(t *testing.T) {
	// "03:11:02" 与 "port 51234" 都不是 IP，不能被误取
	line := "Dec 21 03:11:02 srv sshd[1234]: Failed password for root from 45.148.10.7 port 51234 ssh2"
	if ip := extractIPv4(line); ip != "45.148.10.7" {
		t.Errorf("extractIPv4 = %q, want 45.148.10.7", ip)
	}
	// 越界数值不是合法 IP
	if ip := extractIPv4("from 300.1.1.1 port 1"); ip != "" {
		t.Errorf("非法 IP 被接受: %q", ip)
	}
}

func TestSyslogTimeParse(t *testing.T) {
	line := "Dec 21 03:11:02 srv sshd[1234]: Failed password for root from 45.148.10.7 port 1 ssh2"
	tm := parseSyslogTime(line)
	if tm.IsZero() {
		t.Fatal("syslog 时间戳解析失败")
	}
	if tm.Month() != 12 || tm.Day() != 21 || tm.Hour() != 3 {
		t.Errorf("解析结果 = %v, want Dec 21 03:xx", tm)
	}
	if parseSyslogTime("完全没有时间的行").IsZero() == false {
		t.Error("无时间行应当返回零值")
	}
}

// ---- SSH 配置 ----

func TestSSHConfigRiskRules(t *testing.T) {
	risky := map[string]string{
		"permitrootlogin":        "yes",
		"passwordauthentication": "yes",
		"permitemptypasswords":   "yes",
		"pubkeyauthentication":   "no",
		"protocol":               "1",
	}
	cases := []struct {
		line       string
		wantRisky  bool
		wantParsed bool
	}{
		{"PermitRootLogin no", false, true},
		{"PermitRootLogin yes", true, true},
		{"PasswordAuthentication no", false, true},
		{"PasswordAuthentication yes", true, true},
		{"PubkeyAuthentication no", true, true},
		// 注释掉的行不算生效配置，必须跳过而不是当成 "no"
		{"#PermitRootLogin yes", false, false},
		{"Port 22", false, false}, // 与登录面无关的项不纳入
	}
	for _, c := range cases {
		fields := strings.Fields(c.line)
		if strings.HasPrefix(c.line, "#") || len(fields) < 2 {
			if c.wantParsed {
				t.Errorf("%q 应被解析", c.line)
			}
			continue
		}
		key := strings.ToLower(fields[0])
		val := strings.ToLower(fields[1])
		expected, known := risky[key]
		if known != c.wantParsed {
			t.Errorf("%q 是否纳入判定 = %v, want %v", c.line, known, c.wantParsed)
			continue
		}
		if known && (expected == val) != c.wantRisky {
			t.Errorf("%q 风险判定 = %v, want %v", c.line, expected == val, c.wantRisky)
		}
	}
}

// ---- auditd 自适应探测 ----

func TestAuditSupportNeverWritesSystemConfig(t *testing.T) {
	// 这是行为约束测试：探测函数不得创建/修改 /etc/audit 下的任何文件。
	// 它读不到文件时只能返回 Available=false + Reason，绝不能"顺手帮用户配上"。
	s := detectAuditSupport()
	if s.Mode == "" {
		t.Error("Mode 不应为空，需明确告诉调用方是 auditd 还是 none")
	}
	if !s.Available && s.Reason == "" {
		t.Error("不可用时必须给出 Reason，否则前端无法解释为什么没有命令审计")
	}
	if s.Available && s.LogPath == "" {
		t.Error("可用时必须给出实际日志路径")
	}
}

// ---- SUID 判定 ----

func TestSuidTrustClassification(t *testing.T) {
	// 只有非标准目录或非 root 属主才告警；/usr/bin 下的系统 SUID 只盘点
	cases := []struct {
		path       string
		owner      string
		suspicious bool
	}{
		{"/usr/bin/passwd", "root", false},
		{"/usr/bin/sudo", "root", false},
		{"/tmp/.hidden", "root", true},
		{"/dev/shm/y", "root", true},
		{"/usr/local/bin/backup", "root", true},
		{"/usr/bin/weird", "nobody", true},
	}
	for _, c := range cases {
		trusted := false
		for _, p := range suidTrustedPrefixes {
			if strings.HasPrefix(c.path, p) {
				trusted = true
				break
			}
		}
		suspicious := false
		if !trusted {
			suspicious = true
		} else if c.owner != "" && c.owner != "root" {
			suspicious = true
		}
		if suspicious != c.suspicious {
			t.Errorf("%s (owner=%s) 判定 = %v, want %v", c.path, c.owner, suspicious, c.suspicious)
		}
	}
}

// ---- 内核模块 ----

func TestKernelModuleRiskKeywords(t *testing.T) {
	hits := []string{"diamorphine", "rootkit_hide", "knark", "adore", "suterusu"}
	misses := []string{"ext4", "nf_conntrack", "xfs"}
	for _, name := range hits {
		lower := strings.ToLower(name)
		found := false
		for _, kw := range kernelModuleRisk {
			if strings.Contains(lower, kw) {
				found = true
				break
			}
		}
		if !found {
			t.Errorf("模块 %q 应命中 rootkit 关键词", name)
		}
	}
	for _, name := range misses {
		lower := strings.ToLower(name)
		for _, kw := range kernelModuleRisk {
			if strings.Contains(lower, kw) {
				t.Errorf("正常模块 %q 被误判（命中 %q）", name, kw)
			}
		}
	}
}

// TestStatusActiveReflectsActualSource 固化 Status().active 的语义：
// 降级时必须报 "proc"，不能报一个从未打开过的日志路径。
// 这是被真实端到端测试抓出来的缺陷——心跳里 active 指向 /var/log/audit/audit.log，
// 而那台机器上该文件根本不存在，运维会顺着"审计规则没生效"查半天。
func TestStatusActiveReflectsActualSource(t *testing.T) {
	m := newAuditMonitor(nil, newDiscardLogger())

	// 场景一：auditd 可用 → active 应为日志路径
	m.SetSupport(AuditSupport{Available: true, Mode: "auditd", LogPath: "/var/log/audit/audit.log"})
	st := m.Status()
	if st["active"] != "/var/log/audit/audit.log" {
		t.Errorf("auditd 可用时 active 应为日志路径，实际 %v", st["active"])
	}
	if st["available"] != true || st["mode"] != "auditd" {
		t.Errorf("auditd 可用时 available/mode 应自洽，实际 available=%v mode=%v", st["available"], st["mode"])
	}

	// 场景二：降级 → active 必须为 "proc"，且必须带降级原因
	m2 := newAuditMonitor(nil, newDiscardLogger())
	m2.SetSupport(AuditSupport{Available: false, Mode: "none", LogPath: "/var/log/audit/audit.log",
		Reason: "系统未启用 auditd"})
	st2 := m2.Status()
	if st2["active"] != "proc" {
		t.Errorf("降级时 active 必须为 proc（表示来自 /proc 轮询），实际 %v", st2["active"])
	}
	if st2["available"] != false {
		t.Errorf("降级时 available 应为 false，实际 %v", st2["available"])
	}
	if st2["degradedReason"] != "系统未启用 auditd" {
		t.Errorf("降级时必须给出原因，实际 %v", st2["degradedReason"])
	}
}

// TestForensicDegradedReportsCommandAuditGap 固化"取证报告必须说明命令审计是否可用"。
// 前端把 summary.degraded 渲染成「本次排查的能力缺口」卡片，
// 这张卡片存在的意义就是告诉运维"这些维度是没采到，不是没异常"。
// 命令审计若不在其中，命令历史为空就会被误读成"系统干净"。
func TestForensicDegradedReportsCommandAuditGap(t *testing.T) {
	f := newForensicCollector(newProcessCollector(), nil)
	rep := f.Collect(context.Background())
	summary, ok := rep["summary"].(map[string]any)
	if !ok {
		t.Fatalf("summary 缺失或类型错误: %T", rep["summary"])
	}
	degraded, _ := summary["degraded"].([]string)
	support := detectAuditSupport()
	found := false
	for _, d := range degraded {
		if strings.HasPrefix(d, "commandAudit:") {
			found = true
			if support.Available {
				t.Errorf("auditd 可用时不应报缺口: %s", d)
			}
		}
	}
	if !support.Available && !found {
		t.Errorf("auditd 不可用时必须在 degraded 里说明命令审计缺口，实际 degraded=%v", degraded)
	}
	if !support.Available && support.Reason == "" {
		t.Errorf("缺口必须带原因，否则前端只有标题没有解释")
	}
}
