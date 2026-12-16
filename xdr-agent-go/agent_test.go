package main

import (
	"archive/zip"
	"context"
	"encoding/binary"
	"io"
	"log"
	"os"
	"path/filepath"
	"runtime"
	"testing"
	"time"
)

func newDiscardLogger() *log.Logger {
	return log.New(io.Discard, "", 0)
}

func TestLoadConfigAndAgentIDPersistence(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "config.yaml")
	content := `# 注释保留检查
agent:
  server_url: http://127.0.0.1:8000/
  agent_id: ''
  command_interval: 10
collector:
  asset_interval: 60
  extra_interval: 600
comm:
  timeout: 15
  compress: false
policy:
  sync_interval: 600
`
	if err := os.WriteFile(path, []byte(content), 0600); err != nil {
		t.Fatal(err)
	}
	cfg, err := loadConfig(path)
	if err != nil {
		t.Fatalf("loadConfig: %v", err)
	}
	if cfg.ServerURL != "http://127.0.0.1:8000" {
		t.Fatalf("server_url 未去尾部斜杠: %q", cfg.ServerURL)
	}
	if cfg.AssetInterval != 60 || cfg.ExtraInterval != 600 || cfg.Compress {
		t.Fatalf("字段解析异常: %+v", cfg)
	}
	if err := saveAgentID(&cfg, "AGENT-TEST123"); err != nil {
		t.Fatalf("saveAgentID: %v", err)
	}
	b, _ := os.ReadFile(path)
	text := string(b)
	if !contains(text, "  agent_id: AGENT-TEST123\n") {
		t.Fatalf("agent_id 未写回: %s\n---\n%s", path, text)
	}
	if !contains(text, "# 注释保留检查") {
		t.Fatalf("注释丢失: %s", text)
	}
	cfg2, err := loadConfig(path)
	if err != nil || cfg2.AgentID != "AGENT-TEST123" {
		t.Fatalf("重新加载 agent_id 失败: %+v err=%v", cfg2, err)
	}
}

func contains(s, sub string) bool {
	for i := 0; i+len(sub) <= len(s); i++ {
		if s[i:i+len(sub)] == sub {
			return true
		}
	}
	return false
}

func TestIncrementalDiff(t *testing.T) {
	dir := t.TempDir()
	tr := newIncrementalTracker(dir)
	items := []map[string]any{
		{"pid": 1, "name": "init", "cpuPercent": 0.1},
		{"pid": 2, "name": "sshd", "cpuPercent": 0.2},
	}
	rt, diff := tr.Diff("PROCESS", items, []string{"pid", "name"})
	if rt != "FULL" || len(diff) != 2 {
		t.Fatalf("首次应为 FULL，得到 %s %d", rt, len(diff))
	}
	// cpuPercent 波动不算变更
	items[0]["cpuPercent"] = 99.9
	rt, diff = tr.Diff("PROCESS", items, []string{"pid", "name"})
	if rt != "NONE" || len(diff) != 0 {
		t.Fatalf("波动指标不应触发上报: %s %d", rt, len(diff))
	}
	// 新增 + 删除
	rt, diff = tr.Diff("PROCESS", []map[string]any{
		{"pid": 1, "name": "init", "cpuPercent": 99.9},
		{"pid": 3, "name": "bash", "cpuPercent": 0.0},
	}, []string{"pid", "name"})
	if rt != "INCREMENTAL" || len(diff) != 2 {
		t.Fatalf("应为 INCREMENTAL，得到 %s %d", rt, len(diff))
	}
	actions := map[string]bool{}
	for _, d := range diff {
		if a, ok := d["action"].(string); ok {
			actions[a] = true
		}
		if _, ok := d["cpuPercent"]; !ok {
			t.Fatalf("diff 项缺少原字段: %v", d)
		}
	}
	if !actions["ADD"] || !actions["REMOVE"] {
		t.Fatalf("未同时包含 ADD/REMOVE: %v", actions)
	}
}

func TestOfflineQueueEnqueueDrainAndTrim(t *testing.T) {
	dir := t.TempDir()
	q := newOfflineQueue(dir, 1, 4, 7)
	for i := 0; i < 6; i++ {
		if err := q.Enqueue("/api/v1/events", []byte(`{"i":`+string(rune('0'+i))+`}`)); err != nil {
			t.Fatalf("Enqueue: %v", err)
		}
	}
	if n := q.Count(); n != 4 {
		t.Fatalf("行数上限未生效，当前 %d 条（应为 4）", n)
	}
	// 第 1 条应被丢弃，保留最新
	sent, remaining, err := q.Drain(2, func(endpoint string, payload []byte) bool {
		return endpoint == "/api/v1/events"
	})
	if err != nil {
		t.Fatalf("Drain: %v", err)
	}
	if sent != 2 || remaining != 2 {
		t.Fatalf("Drain 数量异常: sent=%d remaining=%d", sent, remaining)
	}
	if _, remaining, _ = q.Drain(10, func(string, []byte) bool { return false }); remaining != 2 {
		t.Fatalf("发送失败不应移除记录，remaining=%d", remaining)
	}
}

func TestParseAuditExecve(t *testing.T) {
	line := `type=EXECVE msg=audit(1700000000.123:456): argc=3 a0="bash" a1="-c" a2="whoami"`
	cmd, pid := parseAuditExecve(line)
	if cmd != "bash -c whoami" || pid != 0 {
		t.Fatalf("EXECVE 解析错误: %q pid=%d", cmd, pid)
	}
	withPid := `audit(1.0:1): ppid=1 pid=4321 type=EXECVE argc=2 a0="/usr/bin/curl" a1="http://x"`
	cmd, pid = parseAuditExecve(withPid)
	if cmd != "/usr/bin/curl http://x" || pid != 4321 {
		t.Fatalf("带 pid 解析错误: %q pid=%d", cmd, pid)
	}
	// PROCTITLE 十六进制兜底
	pt := `pid=99 type=PROCTITLE proctitle=2F62696E2F7368002D63006C7300`
	cmd, pid = parseAuditExecve(pt)
	if cmd != "/bin/sh -c ls" || pid != 99 {
		t.Fatalf("PROCTITLE 解析错误: %q pid=%d", cmd, pid)
	}
}

func TestParseDNSQuery(t *testing.T) {
	msg := make([]byte, 12)
	binary.BigEndian.PutUint16(msg[4:6], 1)
	for _, label := range []string{"example", "com"} {
		msg = append(msg, byte(len(label)))
		msg = append(msg, label...)
	}
	msg = append(msg, 0, 0, 1, 0, 1)
	if got := parseDNSQuery(msg); got != "example.com" {
		t.Fatalf("DNS 解析错误: %q", got)
	}
	// 响应包不解析
	binary.BigEndian.PutUint16(msg[2:4], 0x8180)
	if got := parseDNSQuery(msg); got != "" {
		t.Fatalf("响应包不应解析: %q", got)
	}
}

func TestOSTypeMapping(t *testing.T) {
	cases := []struct {
		rel  map[string]string
		want string
	}{
		{map[string]string{"ID": "kylin", "ID_LIKE": "fedora"}, "KYLIN"},
		{map[string]string{"ID": "uniontech", "ID_LIKE": "debian"}, "UOS"},
		{map[string]string{"ID": "openEuler"}, "EULER"},
		{map[string]string{"ID": "ubuntu"}, "LINUX"},
	}
	for _, c := range cases {
		if got, _ := mapOSType(c.rel); got != c.want {
			t.Errorf("mapOSType(%v)=%s want %s", c.rel, got, c.want)
		}
	}
	if normalizeArch("amd64") != "x86_64" || normalizeArch("arm64") != "arm64" || normalizeArch("loong64") != "loongarch64" {
		t.Fatal("arch 归一化错误")
	}
}

func TestLinuxCollectorsSmoke(t *testing.T) {
	if _, err := os.Stat("/proc/self/stat"); err != nil {
		t.Skip("非 Linux 环境")
	}
	procs, err := newProcessCollector().Collect()
	if err != nil || len(procs) == 0 {
		t.Fatalf("进程采集失败: %d %v", len(procs), err)
	}
	foundSelf := false
	for _, p := range procs {
		if p.PID == os.Getpid() {
			foundSelf = true
		}
	}
	if !foundSelf {
		t.Fatal("进程列表缺少自身 PID")
	}
	host, _ := HostCollector{}.Collect()
	if host["memory"] == nil {
		t.Fatal("主机采集缺少 memory")
	}
	if _, err := CollectPorts(); err != nil {
		t.Fatalf("端口采集失败: %v", err)
	}
	sw, _ := CollectSoftware()
	_ = sw
	// 队列+策略（不发网络请求，仅实例化）
	logger := newDiscardLogger()
	comm := newComm(defaultConfig(t.TempDir()), logger)
	audit := newAuditMonitor(comm, logger)
	if len(audit.builtin) != len(builtinRuleDefs) {
		t.Fatalf("内置命令规则编译失败: %d/%d", len(audit.builtin), len(builtinRuleDefs))
	}
	audit.applyPolicy(map[string]any{
		"commands": map[string]any{
			"minLevel": "HIGH",
			"rules": []any{
				map[string]any{"name": "test-block", "pattern": "evilcmd", "severity": "MEDIUM", "action": "BLOCK"},
			},
		},
	})
	if r := audit.evaluate("echo evilcmd now"); r == nil || r.Action != "BLOCK" {
		t.Fatalf("BLOCK 规则未命中: %+v", r)
	}
	if r := audit.evaluate("echo normal"); r != nil {
		t.Fatalf("干净命令误报: %+v", r)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	report := newForensicCollector(newProcessCollector(), newExtraCollector(t.TempDir(), 600, logger)).Collect(ctx)
	for _, key := range []string{"summary", "persistence", "processes", "network", "fileResidue", "accounts", "softwares", "dnsCache", "cmdHistory"} {
		if _, ok := report[key]; !ok {
			t.Fatalf("取证报告缺少字段 %s", key)
		}
	}
	if status, _, items := complianceCheck(ctx); status == "" || len(items) < 2 {
		t.Fatalf("合规检查结果异常: %s %d", status, len(items))
	}
}

func TestSelectZipEntryByArch(t *testing.T) {
	dir := t.TempDir()
	zipPath := filepath.Join(dir, "pkg.zip")
	f, err := os.Create(zipPath)
	if err != nil {
		t.Fatal(err)
	}
	zw := zip.NewWriter(f)
	for _, name := range []string{"install.sh", "README.md", "config.yaml", "xdr-agent-linux-amd64", "xdr-agent-linux-arm64", "xdr-agent-linux-loong64"} {
		w, _ := zw.Create(name)
		_, _ = w.Write([]byte("x"))
	}
	_ = zw.Close()
	_ = f.Close()
	zr, err := zip.OpenReader(zipPath)
	if err != nil {
		t.Fatal(err)
	}
	defer zr.Close()
	picked := selectZipEntry(&zr.Reader)
	if picked == nil {
		t.Fatal("未选出二进制")
	}
	// 当前测试二进制按 GOOS=linux GOARCH=amd64 编译，应命中 amd64 条目
	want := "xdr-agent-linux-" + runtime.GOARCH
	if picked.Name != want {
		t.Fatalf("选错条目: got=%s want=%s", picked.Name, want)
	}
}

func TestUpgradeCompatibilityAndState(t *testing.T) {
	logger := newDiscardLogger()
	cfg := defaultConfig(t.TempDir())
	comm := newComm(cfg, logger)
	m := newUpgradeManager(cfg, comm, logger)
	if ok, reason := m.compatible("windows", "x86_64"); ok {
		t.Fatalf("Windows 包不应匹配 Linux 探针: %s", reason)
	}
	if ok, reason := m.compatible("linux", normalizeArch(runtime.GOARCH)); !ok {
		t.Fatalf("linux/当前架构包应匹配: %s", reason)
	}
	if ok, reason := m.compatible("kylin", "x86_64"); ok && runtime.GOARCH != "amd64" {
		t.Fatalf("非 x86 不应匹配 x86_64: %s", reason)
	}
	st := &upgradeState{TaskID: "t1", TargetVersion: AgentVersion, FromVersion: "3.0.0", StartedAt: isoTime(time.Now())}
	if err := m.writeState(st); err != nil {
		t.Fatalf("写升级状态失败: %v", err)
	}
	got := m.readState()
	if got == nil || got.TargetVersion != AgentVersion || got.TaskID != "t1" {
		t.Fatalf("读升级状态不一致: %+v", got)
	}
	m.clearState()
	if m.readState() != nil {
		t.Fatal("清理状态失败")
	}
}
