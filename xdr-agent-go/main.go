package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

type Agent struct {
	cfg      Config
	logger   *log.Logger
	comm     *Comm
	health   *Health
	proc     *ProcessCollector
	traffic  *TrafficCollector
	audit    *AuditMonitor
	chain    *ChainDetector
	scan     *scanDetector
	extra    *ExtraCollector
	forensic *ForensicCollector
	policy   *PolicyManager
	inc      *IncrementalTracker
	upgrade  *UpgradeManager
	startAt  time.Time

	mu           sync.Mutex
	lastSuccess  map[string]time.Time
	lastErrors   map[string]string
	userInfoSent bool
}

var severityOrder = map[string]int{"LOW": 1, "MEDIUM": 2, "HIGH": 3, "CRITICAL": 4}

// setupLogger 同时写 stdout 与 logs/agent.log。
//
// 返回的 io.Closer 是日志文件的关闭句柄：轮转后每份备份都曾是当前文件，
// 不关会泄漏 fd。调用方必须 defer 关闭（旧实现在此返回 *os.File）。
//
// 日志文件打不开不算致命：退化为只写 stdout，探针仍需启动——
// 否则磁盘满/权限错会让终端彻底离线，比丢日志严重得多。
func setupLogger(cfg Config) (*log.Logger, io.Closer) {
	writers := []io.Writer{os.Stdout}
	logPath := filepath.Join(cfg.BaseDir, "logs", "agent.log")
	if w, err := newRotatingWriter(logPath, int64(cfg.LogMaxBytes), cfg.LogBackupCount); err == nil {
		writers = append(writers, w)
		return log.New(io.MultiWriter(writers...), "", log.LstdFlags), w
	} else {
		fmt.Fprintf(os.Stderr, "日志文件不可写，仅输出到 stdout: %v\n", err)
	}
	return log.New(io.MultiWriter(writers...), "", log.LstdFlags), nil
}

// acquireSingleInstance 用 flock 独占锁避免计划任务/手工重复启动造成双采集、互相干扰
func acquireSingleInstance(baseDir string) (*os.File, bool) {
	lockPath := filepath.Join(baseDir, "agent.lock")
	f, err := os.OpenFile(lockPath, os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, false
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX|syscall.LOCK_NB); err != nil {
		f.Close()
		return nil, false
	}
	// 写 pid 便于排查
	_ = f.Truncate(0)
	_, _ = f.WriteAt([]byte(strconv.Itoa(os.Getpid())+"\n"), 0)
	return f, true
}

func main() {
	configPath := flag.String("config", "", "config.yaml 路径（默认与二进制同目录）")
	showVersion := flag.Bool("version", false, "打印版本后退出")
	doctor := flag.Bool("doctor", false, "输出 JSON 自检结果，不启动采集与网络请求")
	flag.Parse()

	if *showVersion {
		fmt.Printf("xdr-agent-go %s (%s/%s)\n", AgentVersion, runtime.GOOS, runtime.GOARCH)
		return
	}

	base := baseDir()
	if *configPath != "" {
		if abs, err := filepath.Abs(*configPath); err == nil {
			base = filepath.Dir(abs)
		}
	}

	if *doctor {
		runDoctor(*configPath, base)
		return
	}

	cfg, err := loadConfig(*configPath)
	if err != nil {
		fmt.Fprintf(os.Stderr, "加载配置失败: %v\n", err)
		os.Exit(2)
	}
	logger, logFile := setupLogger(cfg)
	if logFile != nil {
		defer logFile.Close()
	}

	lock, ok := acquireSingleInstance(cfg.BaseDir)
	if !ok {
		logger.Printf("已有实例在运行（%s 被占用），本次退出", filepath.Join(cfg.BaseDir, "agent.lock"))
		return
	}
	defer func() {
		_ = syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
		lock.Close()
	}()

	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	sigCh := make(chan os.Signal, 2)
	signal.Notify(sigCh, syscall.SIGTERM, syscall.SIGINT)
	go func() {
		s := <-sigCh
		logger.Printf("收到退出信号 %v，开始停止采集与补传", s)
		cancel()
	}()

	agent := newAgent(cfg, logger)
	logger.Printf("xdr-agent-go %s 启动: pid=%d os=%s arch=%s dir=%s", AgentVersion, os.Getpid(), getOSInfo().OsType, getOSInfo().Arch, cfg.BaseDir)
	agent.Run(ctx)
	logger.Printf("xdr-agent-go 已退出")
}

func newAgent(cfg Config, logger *log.Logger) *Agent {
	comm := newComm(cfg, logger)
	health := newHealth()
	health.SetCaps(capabilities())
	audit := newAuditMonitor(comm, logger)
	proc := newProcessCollector()
	extra := newExtraCollector(cfg.BaseDir, cfg.ExtraInterval, logger)
	a := &Agent{
		cfg: cfg, logger: logger, comm: comm, health: health,
		proc: proc, traffic: newTrafficCollector(), audit: audit, extra: extra,
		// 链检测必须显式判空处理：cfg.DetectChainEnabled 关闭时为 nil，
		// 调度处用它决定是否挂 PROC_SCAN 循环（见 startLoops）。
		chain: chainOrNil(cfg, comm, logger),
		// 扫描检测器常驻构造（即使当前关闭）：它只是持有空 map，
		// 开销可忽略，而"关闭时构造为 nil"会让 runTraffic 里每轮都要判空两遍。
		// 是否真的判定由 scanThresholdsFrom(cfg).Enabled 决定。
		scan:        newScanDetector(localIPv4s()),
		forensic:    newForensicCollector(proc, extra),
		inc:         newIncrementalTracker(cfg.BaseDir),
		startAt:     time.Now(),
		lastSuccess: map[string]time.Time{},
		lastErrors:  map[string]string{},
	}
	a.policy = newPolicyManager(comm, audit, logger)
	a.upgrade = newUpgradeManager(cfg, comm, logger)
	return a
}

// chainOrNil 按配置决定是否启用进程链检测。
//
// 为什么用 nil 而不是一个 enabled=false 的空对象：调度处要靠 nil 判断
// 是否连 /proc 采集循环都不用起——一台关掉检测的终端不该每 10 秒白采一次全表。
func chainOrNil(cfg Config, comm *Comm, logger *log.Logger) *ChainDetector {
	if !cfg.DetectChainEnabled {
		logger.Printf("进程链检测已在配置中关闭（detect.chain_enabled=false）")
		return nil
	}
	return newChainDetector(comm, logger)
}

// chainStatus 返回进程链检测状态；未启用时明确返回 enabled=false 而不是空对象。
// 空对象与"启用了但没命中"在 JSON 上都是 {}，前端分不清是关掉了还是没数据。
func chainStatus(c *ChainDetector) map[string]any {
	if c == nil {
		return map[string]any{"enabled": false, "mode": "disabled", "reason": "配置中已关闭 detect.chain_enabled"}
	}
	return c.Status()
}

func (a *Agent) markSuccess(name string) {
	a.mu.Lock()
	a.lastSuccess[name] = time.Now()
	a.lastErrors[name] = ""
	a.mu.Unlock()
}

func (a *Agent) markError(name string, err error) {
	a.mu.Lock()
	if len(a.lastErrors) > 30 {
		a.lastErrors = map[string]string{}
	}
	a.lastErrors[name] = truncate(err.Error(), 200)
	a.mu.Unlock()
}

// startLoop 周期任务：单调度协程内隔离 panic，避免某采集器崩溃带死整个探针
func (a *Agent) startLoop(ctx context.Context, name string, interval time.Duration, firstDelay time.Duration, fn func(context.Context)) {
	if interval <= 0 {
		return
	}
	go func() {
		timer := time.NewTimer(firstDelay)
		defer timer.Stop()
		select {
		case <-ctx.Done():
			return
		case <-timer.C:
		}
		a.safeRun(ctx, name, fn)
		ticker := time.NewTicker(interval)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				a.safeRun(ctx, name, fn)
			}
		}
	}()
}

func (a *Agent) safeRun(ctx context.Context, name string, fn func(context.Context)) {
	defer func() {
		if r := recover(); r != nil {
			a.logger.Printf("任务 %s 发生 panic，已隔离: %v", name, r)
			a.health.Record(name, "failed", 0, fmt.Sprintf("panic: %v", r))
		}
	}()
	fn(ctx)
}

func (a *Agent) Run(ctx context.Context) {
	// 1. 令牌没有则先注册（失败不退出，周期任务里会通过 401 重试）
	if a.comm.getToken() == "" {
		if _, err := a.comm.Register(ctx); err != nil {
			a.logger.Printf("首次注册失败（将自动重试）: %v", err)
		}
	}
	// 2. 探测 auditd 可用性（只读，不写系统审计配置），再决定命令审计走哪条路
	auditSupport := detectAuditSupport()
	a.audit.SetSupport(auditSupport)
	if auditSupport.Available {
		a.logger.Printf("命令审计数据源: auditd (%s)", auditSupport.LogPath)
		go a.audit.Run(ctx)
	} else {
		a.logger.Printf("命令审计降级为 /proc 轮询: %s", auditSupport.Reason)
	}
	go a.traffic.Start(ctx)
	defer a.traffic.Stop()

	// 2. 启动时先做一轮同步，避免等待首个周期
	a.safeRun(ctx, "POLICY", a.runPolicy)
	a.safeRun(ctx, "HEARTBEAT", a.runHeartbeat)

	// 3. 周期任务
	a.startLoop(ctx, "PROCESS", time.Duration(a.cfg.AssetInterval)*time.Second, 2*time.Second, a.runProcess)
	a.startLoop(ctx, "NETWORK", time.Duration(a.cfg.AssetInterval)*time.Second, 4*time.Second, a.runNetwork)
	a.startLoop(ctx, "HOST", time.Duration(a.cfg.AssetInterval)*time.Second, 6*time.Second, a.runHost)
	a.startLoop(ctx, "TRAFFIC", time.Duration(a.cfg.AssetInterval)*time.Second, 8*time.Second, a.runTraffic)
	a.startLoop(ctx, "EXTRA", time.Duration(a.cfg.ExtraInterval)*time.Second, 10*time.Second, a.runExtra)
	a.startLoop(ctx, "FORENSIC", time.Duration(a.cfg.ForensicInterval)*time.Second, 30*time.Second, a.runForensicScheduled)
	a.startLoop(ctx, "COMMANDS", time.Duration(a.cfg.CommandInterval)*time.Second, 3*time.Second, a.runCommands)
	// /proc 轮询：命令审计兜底 + 进程链检测，共用同一次采集。
	//
	// 周期复用 command_interval（默认 10s 下限 5s）：与资产采集同频（60s）会漏掉
	// 大量短命进程——反弹 shell 的 `sh -c` 往往只活几秒。
	//
	// 关键点：这个循环**不能**只在 auditd 不可用时启动。
	// 分两件事看：
	//   - 命令审计（ScanProcOnce）：auditd 可用时不必跑，否则同一命令被两条路径各报一次；
	//   - 进程链检测（ScanEntries）：与 auditd 毫无关系——auditd 的 EXECVE 只给命令行，
	//     不给 ppid，拿不到父子关系。所以**有 auditd 的机器也必须跑**。
	// 早期写法把整个循环包在 `if !auditSupport.Available` 里，一旦这么挂链检测，
	// 所有装了 auditd 的生产服务器上链检测就是死的，而且不报错——又是"看着在工作"。
	hasChain := a.chain != nil
	if !auditSupport.Available || hasChain {
		a.startLoop(ctx, "PROC_SCAN", time.Duration(a.cfg.CommandInterval)*time.Second, 6*time.Second, func(ctx context.Context) {
			entries, err := a.proc.Collect()
			if err != nil {
				a.health.Record("PROC_SCAN", "failed", 0, err.Error())
				a.markError("PROC_SCAN", err)
				return
			}
			if !auditSupport.Available {
				a.audit.ScanProcEntries(ctx, entries)
			}
			if hasChain {
				found := a.chain.ScanEntries(ctx, entries)
				if len(found) > 0 {
					a.chain.Report(ctx, found)
				}
				a.health.Record("PROC_SCAN", "ok", len(entries), "")
				a.markSuccess("PROC_SCAN")
			}
		})
	}
	a.startLoop(ctx, "HEARTBEAT", time.Duration(a.cfg.HeartbeatInterval)*time.Second, 0, a.runHeartbeat)
	a.startLoop(ctx, "FLUSH", time.Duration(a.cfg.FlushInterval)*time.Second, 15*time.Second, a.runFlush)
	a.startLoop(ctx, "POLICY", time.Duration(a.cfg.PolicyInterval)*time.Second, 0, a.runPolicy)
	a.startLoop(ctx, "COMPLIANCE", time.Duration(a.cfg.ComplianceInterval)*time.Second, 20*time.Second, a.runCompliance)
	a.startLoop(ctx, "UPGRADE", time.Duration(a.cfg.UpgradeInterval)*time.Second, 5*time.Second, a.runUpgrade)

	<-ctx.Done()
	// 给正在进行的发送/落盘留一点收尾时间
	time.Sleep(300 * time.Millisecond)
}

// ---------- 采集与上报 ----------

func (a *Agent) runProcess(ctx context.Context) {
	entries, err := a.proc.Collect()
	if err != nil {
		a.health.Record("PROCESS", "failed", 0, err.Error())
		a.markError("PROCESS", err)
		return
	}
	items := make([]map[string]any, 0, len(entries))
	for _, p := range entries {
		items = append(items, map[string]any{
			"pid": p.PID, "name": p.Name, "createTime": p.CreateTime,
			"username": p.Username, "cpuPercent": p.CPUPercent, "path": p.Path,
			// ppid 必须上报：没有它服务端还原不出进程树，「nginx 派生了 shell」
			// 这类检测结论在页面上只能是一句话、无法自证。
			// 采集器一直在读（collect_basic.go parseProcStat 的 rest[1]），
			// 这里漏了就等于白采——和 cmdline 当初漏报是同一个形态的缺陷。
			"ppid": p.PPID,
			// cmdline 必须上报：Linux 没有 4688 进程创建审计，
			// /proc/<pid>/cmdline 是唯一能拿到完整命令行的来源。
			// 采集器一直有读（collect_basic.go），只是这里漏了没带上去，
			// 导致进程资产只有名字和路径、看不到"拿什么参数在跑"，
			// 入侵排查时无法区分 /usr/bin/python3 是业务脚本还是反弹 shell 载荷。
			// 截断到 500：超长参数（如 java -cp 巨型 classpath）对大字段没意义，
			// 且会把上报体积顶上去。
			"cmdline":       truncate(p.Cmdline, 500),
			"memoryPercent": p.MemoryPct,
		})
	}
	a.reportDiff(ctx, "PROCESS", items, []string{"pid", "name", "createTime"})
	if len(items) == 0 {
		a.health.Record("PROCESS", "empty", 0, "")
		return
	}
	a.health.Record("PROCESS", "ok", len(items), "")
	a.markSuccess("PROCESS")
}

func (a *Agent) runNetwork(ctx context.Context) {
	ports, err := CollectPorts()
	if err != nil {
		a.health.Record("NETWORK", "failed", 0, err.Error())
		a.markError("NETWORK", err)
		return
	}
	items := make([]map[string]any, 0, len(ports))
	for _, p := range ports {
		items = append(items, map[string]any{
			"protocol": p.Protocol, "localAddr": p.LocalAddr, "remoteAddr": p.RemoteAddr,
			"pid": p.PID, "status": p.Status, "processName": p.ProcessName,
		})
	}
	a.reportDiff(ctx, "NETWORK", items, []string{"protocol", "localAddr", "remoteAddr", "pid"})
	if len(items) == 0 {
		a.health.Record("NETWORK", "empty", 0, "")
		return
	}
	a.health.Record("NETWORK", "ok", len(items), "")
	a.markSuccess("NETWORK")
}

func (a *Agent) runHost(ctx context.Context) {
	data, degraded := HostCollector{}.Collect()
	a.reportEvent(ctx, "HOST", map[string]any{"items": data, "reportType": "FULL"}, "LOW")
	count := len(data)
	if degraded != nil && len(degraded) > 0 {
		a.health.Record("HOST", "degraded", count, strings.Join(degraded, "; "))
		return
	}
	a.health.Record("HOST", "ok", count, "")
}

// observeScanTraffic 把本周期流量喂给扫描检测器，并在周期末做一次判定。
//
// 为什么不放在 TrafficCollector 内部：采集器的职责是"把包变成行"，
// 检测是"从行里看出行为"。混在一起会让采集器同时承担选型与判定，
// 且检测开关会侵入抓包路径。分开后，关掉检测只是不调用这个函数，
// 抓包与上报完全不受影响。
func (a *Agent) observeScanTraffic(ctx context.Context, rows []map[string]any) {
	if a.scan == nil {
		return
	}
	th := scanThresholdsFrom(a.cfg)
	if !th.Enabled {
		// 关闭时不仅不判定，也不累积：留着 map 只会在内存里攒一堆没人看的数据。
		a.scan.Reset()
		return
	}
	a.scan.Observe(rows)
	found := a.scan.Take(th)
	if len(found) == 0 {
		return
	}
	// 走 DETECT 事件：只落 detection 表，不进 alert 表。
	// 与进程链检测同一策略——扫描在内网是常态（漏扫平台、资产测绘），
	// 直接告警会淹没研判人。先让人在列表里看到，确认有价值后再逐条升级。
	//
	// **每条单独发一个事件，不要包成 {"items":[...]}**：
	// 服务端 ingestDetection 是按"扁平单条"解析的（读 data["rule_id"]、
	// data["extra"]），与 detect_chain.go 的上报格式一致。
	// 包一层 items 会让所有字段取到 null，生成一堆 UNKNOWN 规则的空记录——
	// 而且不会报错，正是那种"看着上报成功、实际全是垃圾"的故障。
	for _, d := range found {
		payload := map[string]any{
			"type":      d.Type,
			"severity":  d.Severity,
			"rule_id":   d.RuleID,
			"rule_name": d.RuleName,
			"mitre":     d.Mitre,
			"summary":   d.Summary,
			"pid":       d.PID,
			"timestamp": d.At,
		}
		if d.Extra != nil {
			payload["extra"] = d.Extra
		}
		a.comm.SendEvent(ctx, "DETECT", payload, "LOW")
	}
	a.logger.Printf("扫描检测: 命中 %d 条", len(found))
}

func (a *Agent) runTraffic(ctx context.Context) {
	rows, dns := a.traffic.Collect()
	count := len(rows) + len(dns)

	// 扫描检测：吃同一批流量行，不额外抓包。
	//
	// 顺序很重要——先 Observe 再上报。Observe 只累加计数，
	// 不影响 rows 本身，所以放在上报前是安全的；
	// 而判定（Take）必须在"本窗口数据已喂完"之后，否则最后一批会漏。
	a.observeScanTraffic(ctx, rows)

	if len(rows) > 0 {
		a.reportEvent(ctx, "TRAFFIC", map[string]any{"items": rows, "reportType": "FULL"}, "LOW")
	}
	if len(dns) > 0 {
		items := make([]map[string]any, 0, len(dns))
		for _, d := range dns {
			items = append(items, map[string]any{"querydnsname": d.QueryDNSName, "timestamp": d.Timestamp})
		}
		a.reportEvent(ctx, "DNS", map[string]any{"items": items, "reportType": "FULL"}, "LOW")
	}
	if rows, err := a.traffic.Status(); !rows {
		reason := "流量采集不可用"
		if err != "" {
			reason = err
		}
		a.health.Record("TRAFFIC", "degraded", count, reason)
		return
	}
	if count == 0 {
		a.health.Record("TRAFFIC", "empty", 0, "")
	} else {
		a.health.Record("TRAFFIC", "ok", count, "")
		a.markSuccess("TRAFFIC")
	}
}

func (a *Agent) runExtra(ctx context.Context) {
	data := a.extra.Collect(ctx)
	reportMap := func(event string, items []map[string]any, keyFields []string) {
		if len(items) == 0 {
			return
		}
		a.reportDiff(ctx, event, items, keyFields)
	}
	reportMap("SOFTWARE", toMapSlice(data["softwares"]), []string{"name", "version"})
	reportMap("USB", toMapSlice(data["usb_devices"]), []string{"deviceId"})
	reportMap("LOGIN", toMapSlice(data["logins"]), []string{"userName", "loginTime"})

	count := len(toMapSlice(data["softwares"])) + len(toMapSlice(data["usb_devices"])) + len(toMapSlice(data["logins"]))
	if deg, ok := data["degraded"].([]string); ok && len(deg) > 0 {
		a.health.Record("EXTRA", "degraded", count, strings.Join(deg, "; "))
		return
	}
	if count == 0 {
		a.health.Record("EXTRA", "empty", 0, "")
		return
	}
	a.health.Record("EXTRA", "ok", count, "")
	a.markSuccess("EXTRA")
}

func toMapSlice(v any) []map[string]any {
	if v == nil {
		return nil
	}
	if s, ok := v.([]map[string]any); ok {
		return s
	}
	return nil
}

func (a *Agent) runForensicScheduled(ctx context.Context) {
	if a.comm.GetAgentID() == "" {
		return
	}
	report := a.forensic.Collect(ctx)
	a.reportEvent(ctx, "INTRUSION_REPORT", report, "LOW")
	if summary, ok := report["summary"].(map[string]any); ok {
		if n, ok := summary["foundAnomalies"].(int); ok {
			a.health.Record("FORENSIC", "ok", n, "")
		}
	}
	a.markSuccess("FORENSIC")
}

func (a *Agent) runCompliance(ctx context.Context) {
	if a.comm.GetAgentID() == "" {
		return
	}
	status, score, items := complianceCheck(ctx)
	details, _ := json.Marshal(items)
	payload := map[string]any{
		"agentId": a.comm.GetAgentID(), "standardId": "", "status": status, "score": score,
		"details": string(details),
	}
	if err := a.comm.PostJSON(ctx, "/api/v1/compliance/results", payload, false); err != nil {
		a.logger.Printf("上报合规结果失败: %v", err)
		a.markError("COMPLIANCE", err)
		return
	}
	a.health.Record("COMPLIANCE", "ok", len(items), status)
	a.markSuccess("COMPLIANCE")
}

func (a *Agent) runHeartbeat(ctx context.Context) {
	a.health.SetCaps(capabilities())
	extra := map[string]any{
		"capabilities":    a.health.Caps(),
		"collectorStatus": a.health.Snapshot(),
		"watchdog": map[string]any{
			"uptimeSec":  int(time.Since(a.startAt).Seconds()),
			"goroutines": runtime.NumGoroutine(),
		},
		"policy": a.policy.Status(),
		// 命令审计的数据源与降级原因必须每轮上报：没有 auditd 的机器上
		// "看不到命令历史"是能力缺失而不是"系统干净"，不告诉前端就会误导研判。
		"commandAudit": a.audit.Status(),
		// 进程链检测状态：必须落到前端可见的位置，否则「只检测不告警」等于没有。
		// 这一路不产生告警，运维在告警列表里永远看不到它，
		// 唯一能证明"它在工作"的就是这三个计数——matched 涨了说明抓到东西了，
		// matched=0 而 deduped 也不动，说明这一路根本没跑起来。
		"processChain": chainStatus(a.chain),
	}
	if a.comm.GetAgentID() == "" {
		return
	}
	a.maybeReportUserInfo(ctx)
	// markSuccess 必须放在 if 里面。原先它写在 if 外面无条件执行，
	// 意味着心跳被 403/500 拒了也照样标记"心跳成功"，
	// collectorStatus 一路绿、终端显示在线，而服务端根本没有这台机器的记录
	// —— 谎报成功比明确失败更难排查。
	if a.comm.SendHeartbeat(ctx, extra) {
		a.markSuccess("HEARTBEAT")
		if a.upgrade != nil {
			a.upgrade.ConfirmAfterHeartbeat(ctx)
		}
	} else {
		a.markError("HEARTBEAT", fmt.Errorf("心跳上报失败"))
	}
}

// runUpgrade 轮询待办升级任务：下载 → SHA-256 校验 → --version 预检 → 原子替换并 exec 重启
func (a *Agent) runUpgrade(ctx context.Context) {
	if a.comm.GetAgentID() == "" || a.upgrade == nil {
		return
	}
	a.upgrade.Poll(ctx)
}

// maybeReportUserInfo 把 config.yaml 里 user_info 段的终端登记信息上报一次（幂等覆盖），
// 断网时在后续心跳周期自动重试；四字段全空则视为未登记，不上报。
func (a *Agent) maybeReportUserInfo(ctx context.Context) {
	a.mu.Lock()
	sent := a.userInfoSent
	a.mu.Unlock()
	if sent {
		return
	}
	c := a.cfg
	if strings.TrimSpace(c.UnitLevel1+c.UnitLevel2+c.UnitLevel3+c.UnitLevel4+c.Department+c.Username+c.Post+c.Phone+c.Email) == "" {
		return
	}
	payload := map[string]any{
		"unitLevel1": c.UnitLevel1, "unitLevel2": c.UnitLevel2,
		"unitLevel3": c.UnitLevel3, "unitLevel4": c.UnitLevel4,
		"department": c.Department, "username": c.Username,
		"post": c.Post, "phone": c.Phone, "email": c.Email,
	}
	endpoint := fmt.Sprintf("/api/v1/assets/%s/asset-user", a.comm.GetAgentID())
	if err := a.comm.PostJSON(ctx, endpoint, payload, false); err != nil {
		a.logger.Printf("上报终端登记信息失败（将在下次心跳重试）: %v", err)
		return
	}
	a.mu.Lock()
	a.userInfoSent = true
	a.mu.Unlock()
	a.logger.Printf("终端登记信息已上报")
}

func (a *Agent) runPolicy(ctx context.Context) {
	if a.comm.GetAgentID() == "" {
		return
	}
	a.policy.Sync(ctx)
}

func (a *Agent) runFlush(ctx context.Context) {
	a.comm.FlushQueue(ctx)
}

func (a *Agent) runCommands(ctx context.Context) {
	if a.comm.GetAgentID() == "" {
		return
	}
	cmds := a.comm.GetPendingCommands(ctx)
	for _, cmd := range cmds {
		cmdType := cmd.CommandType
		data := map[string]any{}
		if len(cmd.CommandData) > 0 {
			_ = json.Unmarshal(cmd.CommandData, &data)
		}
		var errMsg string
		switch cmdType {
		case "TERMINATE_PROCESS", "TERMINATE":
			pid := intField(data, "pid")
			if pid <= 0 {
				errMsg = fmt.Sprintf("PID %d 非法", pid)
			} else if _, err := os.Stat(fmt.Sprintf("/proc/%d", pid)); err != nil {
				errMsg = fmt.Sprintf("PID %d 不存在", pid)
			} else if err := syscall.Kill(pid, syscall.SIGTERM); err != nil {
				errMsg = fmt.Sprintf("终止 PID %d 失败: %v", pid, err)
			}
		case "DELETE_FILE":
			path, _ := data["filePath"].(string)
			if path == "" {
				errMsg = "缺少 filePath"
			} else if info, err := os.Lstat(path); err != nil {
				errMsg = fmt.Sprintf("文件 %s 不存在", path)
			} else if info.IsDir() {
				errMsg = fmt.Sprintf("拒绝删除目录 %s", path)
			} else if err := os.Remove(path); err != nil {
				errMsg = fmt.Sprintf("删除失败: %v", err)
			}
		case "INTRUSION_SCAN":
			report := a.forensic.Collect(ctx)
			a.reportEvent(ctx, "INTRUSION_REPORT", report, "HIGH")
		default:
			errMsg = "不支持的指令类型: " + cmdType
		}
		if errMsg == "" {
			a.comm.UpdateCommandStatus(ctx, cmd.ID, "EXECUTED", "")
			a.logger.Printf("指令执行成功: %s %v", cmdType, cmd.ID)
		} else {
			a.comm.UpdateCommandStatus(ctx, cmd.ID, "FAILED", errMsg)
			a.logger.Printf("指令执行失败: %s %v: %s", cmdType, cmd.ID, errMsg)
		}
	}
}

func intField(m map[string]any, key string) int {
	switch v := m[key].(type) {
	case float64:
		return int(v)
	case int:
		return v
	case string:
		n, _ := strconv.Atoi(v)
		return n
	}
	return 0
}

// reportDiff 走增量比对：无变化不上报，变化按 FULL/INCREMENTAL 上报
func (a *Agent) reportDiff(ctx context.Context, eventType string, items []map[string]any, keyFields []string) {
	reportType, diff := a.inc.Diff(eventType, items, keyFields)
	if reportType == "NONE" || len(diff) == 0 {
		return
	}
	a.reportEvent(ctx, eventType, map[string]any{"items": diff, "reportType": reportType}, "LOW")
}

func (a *Agent) reportEvent(ctx context.Context, eventType string, payload map[string]any, priority string) {
	a.comm.SendEvent(ctx, eventType, payload, priority)
}

// reportAlert 统一告警出口：按策略 alert.minLevel 过滤低危
func (a *Agent) ReportAlert(ctx context.Context, alert map[string]any) {
	sev := strings.ToUpper(fmt.Sprint(alert["severity"]))
	if levelOrder[sev] == 0 {
		sev = "MEDIUM"
		alert["severity"] = sev
	}
	minLv := a.policy.AlertMinLevel()
	if severityOrder[sev] < severityOrder[minLv] {
		a.logger.Printf("忽略低危检测事件[%s]: %v %v", sev, alert["type"], alert["rule_name"])
		return
	}
	prio := "HIGH"
	if sev == "CRITICAL" {
		prio = "CRITICAL"
	}
	a.comm.SendEvent(ctx, "ALERT", alert, prio)
}

// ---------- --doctor ----------

func runDoctor(configPath, base string) {
	report := map[string]any{
		"agentVersion": AgentVersion,
		"basePath":     base,
		"os": map[string]any{
			"osType": getOSInfo().OsType, "osVersion": getOSInfo().OsVersion,
			"osPrettyName": getOSInfo().OsPrettyName, "kernel": getOSInfo().Kernel,
			"arch": getOSInfo().Arch, "distroId": getOSInfo().DistroID,
		},
		"capabilities": capabilities(),
		"cache":        map[string]any{},
		"tokenPresent": false,
	}
	cfg, err := loadConfig(configPath)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			report["configWarnings"] = []string{"未找到 config.yaml"}
		} else {
			report["configWarnings"] = []string{err.Error()}
		}
	} else {
		report["configWarnings"] = []string{}
		report["config"] = map[string]any{
			"serverURL": cfg.ServerURL, "agentId": cfg.AgentID,
			"assetInterval": cfg.AssetInterval, "heartbeatInterval": cfg.HeartbeatInterval,
			"extraInterval": cfg.ExtraInterval, "forensicInterval": cfg.ForensicInterval,
			"auditSupport": detectAuditSupport(),
		}
	}
	cache := map[string]any{}
	qpath := filepath.Join(base, "event_queue.ndjson")
	if st, err := os.Stat(qpath); err == nil {
		cache["queueSizeBytes"] = st.Size()
		q := newOfflineQueue(base, 50, 200000, 7)
		cache["queuedEvents"] = q.Count()
	} else {
		cache["queuedEvents"] = 0
	}
	report["cache"] = cache
	if _, err := os.Stat(filepath.Join(base, ".agent_token")); err == nil {
		report["tokenPresent"] = true
	}
	enc := json.NewEncoder(os.Stdout)
	enc.SetIndent("", "  ")
	_ = enc.Encode(report)
}
