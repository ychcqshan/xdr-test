package main

import (
	"context"
	"encoding/json"
	"io"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
)

// 这组测试的每个断言都对应一种"链检测看起来在工作、实际什么都没抓"的失效模式。
//
// 为什么不能只测 matchChainRule：
//   - 只测规则匹配 = 证明"正则/集合写对了"，证明不了"这条链路真能发出去"；
//   - 只测发出去 = 证明"HTTP 有响应"，证明不了"发的是 DETECT 而不是 ALERT"
//     （后者会立刻推翻用户要求的"只检测不告警"）。
//
// 所以下面既有纯函数测试，也有走真实 HTTP 的端到端测试，且断言里显式检查
// 事件类型必须是 DETECT，出现 ALERT 即失败。

// mkProc 构造一个进程条目，把样板参数收敛到一处。
func mkProc(pid, ppid int, name, path, cmdline, user string) processEntry {
	return processEntry{PID: pid, PPID: ppid, Name: name, Path: path, Cmdline: cmdline, Username: user}
}

// collectFakeServer 是专门用于链检测的假服务端：记录每条事件的 eventType。
type collectFakeServer struct {
	mu     sync.Mutex
	events []map[string]any
	types  []string
	srv    *httptest.Server
}

func newCollectFakeServer() *collectFakeServer {
	f := &collectFakeServer{}
	mux := http.NewServeMux()
	mux.HandleFunc("/api/v1/events", func(w http.ResponseWriter, r *http.Request) {
		body, _ := io.ReadAll(r.Body)
		var m map[string]any
		if err := json.Unmarshal(body, &m); err == nil {
			f.mu.Lock()
			f.events = append(f.events, m)
			if t, ok := m["eventType"].(string); ok {
				f.types = append(f.types, t)
			}
			f.mu.Unlock()
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write([]byte(`{"code":200,"message":"ok","data":null}`))
	})
	// 其它端点一律 200，避免因为"别的请求 404"污染判定
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		_, _ = w.Write([]byte(`{"code":200,"message":"ok","data":null}`))
	})
	f.srv = httptest.NewServer(mux)
	return f
}

func (f *collectFakeServer) snapshot() ([]map[string]any, []string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	ev := make([]map[string]any, len(f.events))
	copy(ev, f.events)
	tp := make([]string, len(f.types))
	copy(tp, f.types)
	return ev, tp
}

func (f *collectFakeServer) close() { f.srv.Close() }

func newChainForTest(t *testing.T, serverURL string) *ChainDetector {
	t.Helper()
	comm := newTestComm(t, serverURL)
	return newChainDetector(comm, newDiscardLogger())
}

// TestChainMatchesWebServerSpawningShell 是主场景：nginx → sh。
// 这条规则的全部价值在于"命令行完全正常也能抓出来"——所以这里刻意让
// 子进程 cmdline 只是一个裸 sh，不命中任何命令审计规则。
func TestChainMatchesWebServerSpawningShell(t *testing.T) {
	cd := newChainForTest(t, "http://127.0.0.1:1")
	entries := []processEntry{
		mkProc(1, 0, "systemd", "/usr/lib/systemd/systemd", "/sbin/init", "root"),
		mkProc(900, 1, "nginx", "/usr/sbin/nginx", "nginx: worker process", "www-data"),
		mkProc(901, 900, "sh", "/bin/sh", "/bin/sh", "www-data"),
	}
	got := cd.ScanEntries(context.Background(), entries)
	if len(got) != 1 {
		t.Fatalf("nginx→sh 应命中 1 条，实际 %d 条：%+v", len(got), got)
	}
	if got[0].RuleID != "CHAIN-WEB-SPAWN-SHELL" {
		t.Errorf("命中规则应为 CHAIN-WEB-SPAWN-SHELL，got %s", got[0].RuleID)
	}
	if got[0].Severity != "CRITICAL" {
		t.Errorf("Web 派生 shell 应为 CRITICAL，got %s", got[0].Severity)
	}
	// 父进程字段必须是"父进程名 + 父进程命令行"，服务端 buildAlertDescription
	// 直接把它拼进描述，只给名字等于丢掉最关键的一环。
	if !strings.HasPrefix(got[0].Parent, "nginx") {
		t.Errorf("parent 字段应包含父进程名，got %q", got[0].Parent)
	}
	if !strings.Contains(got[0].Parent, "worker process") {
		t.Errorf("parent 字段应包含父进程命令行，got %q", got[0].Parent)
	}
}

// TestChainWhitelistLayers 直接对 whitelisted() 分层验证。
//
// 为什么必须分层单测、而不能只走 ScanEntries 端到端：
// 端到端测试里"没有产出检测"有三种可能原因——白名单拦了、规则没命中、去重吃了。
// 三者不可区分，于是**任何一层白名单被删掉，测试都可能照样绿**。
// 初始版本就是这么写的：第一层被 `if false` 关掉后，sshd→bash 依然 PASS，
// 因为 sshd 压根不在任何规则的 Parents 里（规则没命中，不是白名单起作用）。
// 那种绿是假的，所以这里逐层断言。
func TestChainWhitelistLayers(t *testing.T) {
	cd := newChainDetector(nil, newDiscardLogger())

	// 第一层：父进程身份。用 bash→sh（bash 在 safeParentNames 里；
	// 虽然当前没有以 bash 为父的规则，但这一层是为将来加规则时兜噪声用的，
	// 必须能独立验证它真的在拦）。
	t.Run("layer1_safe_parent", func(t *testing.T) {
		p := mkProc(1, 0, "bash", "/bin/bash", "-bash", "root")
		c := mkProc(2, 1, "python3", "/usr/bin/python3", "python3 -c 'x'", "root")
		if !cd.whitelisted(p, c) {
			t.Errorf("父进程 bash 属合法派生者，应被第一层拦掉")
		}
	})

	// 第二层：子进程路径。父进程刻意选一个**确实在规则里的** nginx，
	// 这样若第二层失效，规则会命中、测试必然红——不会出现"白名单没生效但也 PASS"。
	t.Run("layer2_vendor_path", func(t *testing.T) {
		p := mkProc(1, 0, "nginx", "/usr/sbin/nginx", "nginx: worker", "www-data")
		c := mkProc(2, 1, "python3", "/opt/app/venv/bin/python3", "/opt/app/venv/bin/python3 w.py", "app")
		if !cd.whitelisted(p, c) {
			t.Errorf("子进程在 /opt 下应被第二层拦掉")
		}
	})

	// 第三层：命令行上下文。同样用规则内父进程，保证失效时必然红。
	t.Run("layer3_ci_context", func(t *testing.T) {
		p := mkProc(1, 0, "nginx", "/usr/sbin/nginx", "nginx: worker", "www-data")
		c := mkProc(2, 1, "sh", "/bin/sh", "sh -c npm run build", "jenkins")
		if !cd.whitelisted(p, c) {
			t.Errorf("命令行含 npm run 应被第三层拦掉")
		}
	})

	// 反向：一个不该被任何层拦的组合，必须返回 false。
	// 这条断言防止白名单写成"恒返回 true"——那种实现会让上面四条全绿而检测恒不生效。
	t.Run("not_whitelisted", func(t *testing.T) {
		p := mkProc(1, 0, "nginx", "/usr/sbin/nginx", "nginx: worker", "www-data")
		c := mkProc(2, 1, "sh", "/bin/sh", "/bin/sh", "www-data")
		if cd.whitelisted(p, c) {
			t.Errorf("nginx→/bin/sh 不应被白名单拦掉，否则整条 WebShell 检测恒不生效")
		}
	})
}

// TestChainWhitelistBlocksLegitParent 端到端验证 sshd→bash 不产出检测。
//
// 注意这条测试单独不足以验证第一层白名单（sshd 不在任何规则的 Parents 里，
// 规则本来就不会命中），它验证的是"运维登录不产生噪声"这个用户可感知的结果。
// 白名单本身的正确性由 TestChainWhitelistLayers 分层负责。
func TestChainWhitelistBlocksLegitParent(t *testing.T) {
	cd := newChainForTest(t, "http://127.0.0.1:1")
	entries := []processEntry{
		mkProc(1, 0, "systemd", "/usr/lib/systemd/systemd", "/sbin/init", "root"),
		mkProc(700, 1, "sshd", "/usr/sbin/sshd", "sshd: root@pts/0", "root"),
		mkProc(701, 700, "bash", "/bin/bash", "-bash", "root"),
	}
	got := cd.ScanEntries(context.Background(), entries)
	if len(got) != 0 {
		t.Fatalf("sshd→bash 是运维登录，不应产出检测，实际命中 %d 条：%+v", len(got), got)
	}
}

// TestChainWhitelistBlocksCiContext 验证第三层白名单：
// jenkins 用 sh 跑构建脚本是合法的，不该报。
func TestChainWhitelistBlocksCiContext(t *testing.T) {
	cd := newChainForTest(t, "http://127.0.0.1:1")
	entries := []processEntry{
		mkProc(1, 0, "systemd", "/usr/lib/systemd/systemd", "/sbin/init", "root"),
		mkProc(800, 1, "java", "/usr/bin/java", "java -jar /var/lib/jenkins/jenkins.war", "jenkins"),
		mkProc(801, 800, "sh", "/bin/sh", "sh -c npm run build", "jenkins"),
	}
	got := cd.ScanEntries(context.Background(), entries)
	if len(got) != 0 {
		t.Fatalf("jenkins 上下文应被白名单拦掉，实际命中 %d 条：%+v", len(got), got)
	}
}

// TestChainWhitelistBlocksVendorPath 验证第二层白名单：子进程在 /opt、/usr/local 下不判。
func TestChainWhitelistBlocksVendorPath(t *testing.T) {
	cd := newChainForTest(t, "http://127.0.0.1:1")
	entries := []processEntry{
		mkProc(1, 0, "systemd", "/usr/lib/systemd/systemd", "/sbin/init", "root"),
		mkProc(900, 1, "nginx", "/usr/sbin/nginx", "nginx: worker process", "www-data"),
		// 业务自己部署在 /opt 下的解释器
		mkProc(902, 900, "python3", "/opt/app/venv/bin/python3", "/opt/app/venv/bin/python3 worker.py", "app"),
	}
	got := cd.ScanEntries(context.Background(), entries)
	if len(got) != 0 {
		t.Fatalf("/opt 下的子进程应被白名单拦掉，实际命中 %d 条：%+v", len(got), got)
	}
}

// TestChainSkipsOrphanChild 验证父进程不在这一屏时不臆测。
//
// /proc 轮询天然会漏掉立即退出的父进程。按 orphan 判定会造成两类错误：
// 把正常进程判成可疑（父进程只是恰好先退出了），以及把真正的攻击漏掉
// （攻击者 fork 后立刻退出父进程）。既然两个方向都不可靠，就不判。
func TestChainSkipsOrphanChild(t *testing.T) {
	cd := newChainForTest(t, "http://127.0.0.1:1")
	entries := []processEntry{
		// 只有一个 sh，父 pid 4242 不在列表里
		mkProc(901, 4242, "sh", "/bin/sh", "/bin/sh", "www-data"),
	}
	got := cd.ScanEntries(context.Background(), entries)
	if len(got) != 0 {
		t.Fatalf("父进程不在采集范围内时不应产出检测，实际 %d 条：%+v", len(got), got)
	}
}

// TestChainDeduplicates 验证同一对进程不会被反复上报。
//
// 不去重的后果很具体：一个长期存活的 WebShell 子进程会被每 10 秒报一次，
// 一天 8640 条，直接把检测发现页刷成噪声。
func TestChainDeduplicates(t *testing.T) {
	cd := newChainForTest(t, "http://127.0.0.1:1")
	entries := []processEntry{
		mkProc(1, 0, "systemd", "/usr/lib/systemd/systemd", "/sbin/init", "root"),
		mkProc(900, 1, "nginx", "/usr/sbin/nginx", "nginx: worker process", "www-data"),
		mkProc(901, 900, "sh", "/bin/sh", "/bin/sh", "www-data"),
	}
	first := cd.ScanEntries(context.Background(), entries)
	second := cd.ScanEntries(context.Background(), entries)
	if len(first) != 1 {
		t.Fatalf("第一轮应命中 1 条，实际 %d", len(first))
	}
	if len(second) != 0 {
		t.Fatalf("第二轮不应重复产出，实际 %d 条", len(second))
	}
	st := cd.Status()
	if st["deduped"].(int) != 1 {
		t.Errorf("deduped 计数应为 1，got %v", st["deduped"])
	}
}

// TestChainPicksMostSevereRule 验证同一进程对命中多条规则时取最严重的。
//
// 反例：规则数组顺序一变，同一条 CRITICAL 就被降级成 MEDIUM，
// 而这种降级不报错、只在页面上表现为"等级标错了"。
func TestChainPicksMostSevereRule(t *testing.T) {
	// java -e ... → bash 同时满足 JAVA-SPAWN-SHELL(HIGH) 与 INTERP-INLINE-SHELL(HIGH)；
	// 但把父进程换成 nginx 时就只有 WEB-SPAWN-SHELL(CRITICAL)。
	cd := newChainForTest(t, "http://127.0.0.1:1")
	entries := []processEntry{
		mkProc(1, 0, "systemd", "/usr/lib/systemd/systemd", "/sbin/init", "root"),
		mkProc(900, 1, "mysqld", "/usr/sbin/mysqld", "/usr/sbin/mysqld", "mysql"),
		mkProc(901, 900, "bash", "/bin/bash", "bash", "mysql"),
	}
	got := cd.ScanEntries(context.Background(), entries)
	if len(got) != 1 {
		t.Fatalf("mysqld→bash 应命中 1 条，实际 %d", len(got))
	}
	if got[0].Severity != "CRITICAL" {
		t.Errorf("数据库派生 shell 应为 CRITICAL，got %s（规则 %s）", got[0].Severity, got[0].RuleID)
	}
}

// TestChainBuildsOrderedChain 验证链的方向与顺序：必须是 [根, ..., 父, 子]。
//
// 顺序反了在页面上表现为"子进程在最上面、根在最下面"，看起来像一棵倒长的树，
// 研判人第一眼会读错因果方向。
func TestChainBuildsOrderedChain(t *testing.T) {
	cd := newChainForTest(t, "http://127.0.0.1:1")
	entries := []processEntry{
		mkProc(1, 0, "systemd", "/usr/lib/systemd/systemd", "/sbin/init", "root"),
		mkProc(500, 1, "dockerd", "/usr/bin/dockerd", "dockerd", "root"),
		mkProc(900, 500, "nginx", "/usr/sbin/nginx", "nginx: worker process", "www-data"),
		mkProc(901, 900, "sh", "/bin/sh", "/bin/sh", "www-data"),
	}
	// dockerd 在第一层白名单里，父进程是 nginx 仍然可判 —— 这里验证的是链本身
	got := cd.ScanEntries(context.Background(), entries)
	if len(got) != 1 {
		t.Fatalf("应命中 1 条，实际 %d", len(got))
	}
	chain := got[0].Chain
	if len(chain) < 3 {
		t.Fatalf("链应至少 3 层（systemd→nginx→sh），实际 %d 层: %+v", len(chain), chain)
	}
	if chain[0]["name"] != "systemd" {
		t.Errorf("链首应为 systemd（根），got %v", chain[0]["name"])
	}
	if chain[len(chain)-1]["name"] != "sh" {
		t.Errorf("链尾应为 sh（子），got %v", chain[len(chain)-1]["name"])
	}
	if chain[len(chain)-2]["name"] != "nginx" {
		t.Errorf("链倒数第二应为 nginx（父），got %v", chain[len(chain)-2]["name"])
	}
}

// TestChainEndToEndEmitsDetectNotAlert 是最重要的一条：走真实 HTTP，
// 断言事件类型必须是 DETECT，一旦出现 ALERT 就说明"只检测不告警"被推翻了。
func TestChainEndToEndEmitsDetectNotAlert(t *testing.T) {
	fake := newCollectFakeServer()
	defer fake.close()

	cd := newChainForTest(t, fake.srv.URL)
	entries := []processEntry{
		mkProc(1, 0, "systemd", "/usr/lib/systemd/systemd", "/sbin/init", "root"),
		mkProc(900, 1, "nginx", "/usr/sbin/nginx", "nginx: worker process", "www-data"),
		mkProc(901, 900, "sh", "/bin/sh", "/bin/sh", "www-data"),
	}
	got := cd.ScanEntries(context.Background(), entries)
	if len(got) != 1 {
		t.Fatalf("应命中 1 条，实际 %d", len(got))
	}
	cd.Report(context.Background(), got)

	events, types := fake.snapshot()
	if len(events) == 0 {
		t.Fatalf("没有发出任何事件：上报链路断了")
	}
	for _, tp := range types {
		if tp == "ALERT" {
			t.Fatalf("链检测发出了 ALERT 事件——会落到告警表，违反「只检测不告警」")
		}
		if tp != "DETECT" {
			t.Errorf("事件类型应为 DETECT，got %s", tp)
		}
	}

	// 事件体内层字段必须齐：服务端 buildAlertDescription 读 parent/process/user/cmd，
	// 少一个页面描述就少一行，而这种缺失不会报错。
	inner, ok := events[0]["eventData"].(map[string]any)
	if !ok {
		t.Fatalf("eventData 应为对象，got %T", events[0]["eventData"])
	}
	for _, k := range []string{"type", "severity", "rule_id", "rule_name", "mitre", "parent", "process", "user", "cmd", "pid"} {
		if _, has := inner[k]; !has {
			t.Errorf("事件体缺少字段 %q（服务端会读它，缺了就少一行描述）", k)
		}
	}
	if inner["type"] != "PROCESS_CHAIN" {
		t.Errorf("type 应为 PROCESS_CHAIN，got %v", inner["type"])
	}
}

// TestChainCoversMultiDistroNames 验证同一类进程在不同发行版上的名字都被认。
//
// 只认 "httpd" 不认 "apache2"，会在 Debian 系上整条规则静默失效——
// 不报错、不告警、页面上什么都没有，最容易被判成"这台机器很干净"。
func TestChainCoversMultiDistroNames(t *testing.T) {
	cases := []struct {
		name   string
		parent string
		path   string
	}{
		{"CentOS httpd", "httpd", "/usr/sbin/httpd"},
		{"Debian apache2", "apache2", "/usr/sbin/apache2"},
		{"php-fpm8", "php-fpm8", "/usr/sbin/php-fpm8"},
		{"postgresql", "postgresql", "/usr/lib/postgresql/14/bin/postgres"},
		{"redis", "redis-server", "/usr/bin/redis-server"},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			cd := newChainForTest(t, "http://127.0.0.1:1")
			entries := []processEntry{
				mkProc(1, 0, "systemd", "/usr/lib/systemd/systemd", "/sbin/init", "root"),
				mkProc(900, 1, c.parent, c.path, c.path, "daemon"),
				mkProc(901, 900, "bash", "/bin/bash", "bash -i", "daemon"),
			}
			got := cd.ScanEntries(context.Background(), entries)
			if len(got) != 1 {
				t.Fatalf("%s 派生 bash 应命中，实际 %d 条", c.parent, len(got))
			}
		})
	}
}

// TestChainDisabledByConfig 验证配置开关真的能关掉。
//
// 关掉的不只是判定，而是整个 /proc 采集循环（见 startLoops 的 hasChain 判断）。
// 如果只关判定不关采集，一台明确关闭检测的机器仍会每 10 秒白采一次全表。
func TestChainDisabledByConfig(t *testing.T) {
	cfg := defaultConfig(t.TempDir())
	if !cfg.DetectChainEnabled {
		t.Fatalf("默认应开启进程链检测：它是 Linux 上唯一的父子关系来源")
	}
	if chainOrNil(func() Config { c := cfg; c.DetectChainEnabled = false; return c }(), nil, newDiscardLogger()) != nil {
		t.Errorf("chain_enabled=false 时应返回 nil（调度处靠它决定不启采集循环）")
	}
}
