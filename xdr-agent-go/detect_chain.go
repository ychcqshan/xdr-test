package main

import (
	"context"
	"log"
	"os"
	"path"
	"strconv"
	"strings"
	"sync"
	"time"
)

// 进程链检测：用 (父进程, 子进程) 二元组识别"谁起了谁"这类攻击形态。
//
// # 为什么需要它
//
// 命令审计（audit.go）只看单个进程的 cmdline。反弹 shell 的命令行当然可疑，
// 但真实入侵里更常见的形态是**命令行完全正常、靠父子关系暴露**：
//
//	nginx  → sh -c "..."          Web 漏洞落地成命令执行
//	mysqld → sh                   数据库 UDF 提权
//	java   → curl | sh            应用层 RCE 下载二阶段载荷
//
// 这三条的 cmdline 分别是 `/bin/sh -c ...`、`/bin/sh`、`curl ... | sh`。
// 单看命令行，「/bin/sh」和运维自己开的 shell 没有任何区别；
// 只有把父进程一起看，才能区分「nginx 起了个 shell」和「运维登录后起 shell」。
//
// # 为什么用二元组而不是完整进程树
//
// 完整进程树（还原 ppid 链、判定 orphan、比对祖先路径）看起来更精确，但在
// /proc 轮询这个前提下反而不可靠：轮询每 10 秒一次，父进程在这期间退出的话，
// 子进程的 ppid 会指向已被回收的 pid，链就断了——**越是依赖长链的规则越容易漏**。
// 二元组只依赖"父、子都在采集到的那一屏里"，稳定性高一个数量级，
// 并且足以覆盖上面三类主场景。
//
// # 白名单为什么是三层
//
// 单层白名单必然在两种方向上各错一次：只按父进程名放行，会漏掉
// 「systemd → bash」这种被写成服务的后门；只按命令行放行，会漏掉
// 「jenkins 用 sh 跑构建脚本」这类合法批量执行。因此分三层，
// 每层各自承担一个维度，任一层命中即跳过：
//
//	1. 父进程身份：init/systemd/sshd/cron 这类"合法起子进程"的常客
//	2. 子进程路径：/usr/local/bin、/opt 下由业务自己部署的解释器
//	3. 上下文：命令行里出现 CI/CD、构建、容器运行时特征
//
// 宁可漏报不可误报：这一路**只检测不告警**（走 DETECT 事件、不落 alert 表），
// 但误报仍会浪费研判人的时间，且会让人对整个检测能力失去信任。

// detection 是一条检测发现。字段名刻意与告警体（ALERT）对齐：
// type/severity/rule_id/mitre/parent/process/user/cmd 都是服务端
// buildAlertDescription 已经在读的键，将来若要把某条规则升级成告警，
// 服务端不需要任何改动。
type detection struct {
	Type     string           `json:"type"`
	Severity string           `json:"severity"`
	RuleID   string           `json:"rule_id"`
	RuleName string           `json:"rule_name"`
	Mitre    string           `json:"mitre"`
	Summary  string           `json:"summary"`
	Parent   string           `json:"parent"`
	Process  string           `json:"process"`
	User     string           `json:"user"`
	Cmd      string           `json:"cmd"`
	PID      int              `json:"pid"`
	Chain    []map[string]any `json:"chain"`
	Extra    map[string]any   `json:"extra,omitempty"`
	At       string           `json:"timestamp"`
}

// chainRule 是一条进程链规则。
//
// parents / children 都按**标识集合**匹配，而不是单个名字：同一类进程在不同发行版上
// comm 字段不一样（postgres / postgresql、httpd / apache2 / apache），
// 写死一个名字会在另一套系统上静默失效——这类失效不报错，只表现为"规则上线了但一条都没命中"。
type chainRule struct {
	ID       string
	Name     string
	Level    string
	Mitre    string
	Summary  string
	Parents  []string
	Children []string
	// NeedParentCmd / NeedChildCmd 对父/子命令行做附加限定。
	// 为空表示不看命令行。用于把「java 起 sh」这种宽泛规则收窄到真正可疑的形态。
	NeedParentCmd []string
	NeedChildCmd  []string
}

var chainRuleDefs = []chainRule{
	{
		ID: "CHAIN-WEB-SPAWN-SHELL", Name: "Web 服务进程派生 shell",
		Level: "CRITICAL", Mitre: "T1190,T1059.004",
		Summary: "Web 服务器/应用服务器派生了交互式 shell，符合 Web 漏洞落地成命令执行的形态",
		Parents: []string{"nginx", "apache2", "httpd", "httpd.worker", "php-fpm", "php-fpm7", "php-fpm8",
			"lighttpd", "caddy", "tomcat", "node", "php", "uwsgi", "gunicorn", "unicorn"},
		Children: []string{"sh", "bash", "dash", "zsh", "ksh", "csh", "tcsh", "ash", "perl", "python", "python3"},
	},
	{
		ID: "CHAIN-DB-SPAWN-SHELL", Name: "数据库进程派生 shell",
		Level: "CRITICAL", Mitre: "T1505.003,T1059.004",
		Summary:  "数据库进程派生了 shell，符合 UDF/存储过程提权或数据库侧命令执行",
		Parents:  []string{"mysqld", "mariadbd", "postgres", "postgresql", "oracle", "tnslsnr", "mongod", "redis-server"},
		Children: []string{"sh", "bash", "dash", "zsh", "ksh", "perl", "python", "python3", "curl", "wget"},
	},
	{
		ID: "CHAIN-MTA-SPAWN-SHELL", Name: "邮件服务进程派生 shell",
		Level: "HIGH", Mitre: "T1190,T1059.004",
		Summary:  "邮件服务进程派生了 shell，符合邮件网关 RCE 或恶意附件执行",
		Parents:  []string{"sendmail", "postfix", "master", "exim", "exim4", "dovecot", "smtpd", "qmail-send"},
		Children: []string{"sh", "bash", "dash", "zsh", "ksh", "perl", "python", "python3", "curl", "wget"},
	},
	{
		ID: "CHAIN-JAVA-SPAWN-SHELL", Name: "Java 进程派生 shell 或下载器",
		Level: "HIGH", Mitre: "T1059.004,T1105",
		Summary:  "Java 进程派生了 shell 或下载器，符合反序列化/表达式注入类 RCE 的二阶段执行",
		Parents:  []string{"java"},
		Children: []string{"sh", "bash", "dash", "zsh", "curl", "wget", "nc", "ncat", "socat", "perl", "python", "python3"},
	},
	{
		ID: "CHAIN-OFFICE-SPAWN-SHELL", Name: "办公/文档软件派生 shell",
		Level: "MEDIUM", Mitre: "T1204.002",
		Summary:  "文档阅读器派生了 shell，符合恶意文档利用链",
		Parents:  []string{"soffice.bin", "soffice", "libreoffice", "evince", "acroread", "okular", "wps", "et", "wpp"},
		Children: []string{"sh", "bash", "dash", "zsh", "perl", "python", "python3"},
	},
	{
		ID: "CHAIN-INTERP-INLINE-SHELL", Name: "解释器内联代码派生 shell",
		Level: "HIGH", Mitre: "T1059.006",
		Summary:       "解释器用 -c/-e 执行内联代码并派生了 shell，是无文件落地攻击的典型形态",
		Parents:       []string{"python", "python3", "perl", "ruby", "node", "php"},
		Children:      []string{"sh", "bash", "dash", "zsh", "ksh"},
		NeedParentCmd: []string{" -c ", " -e ", " -r ", "-c\"", "-e\""},
	},
}

// detectorWhitelist 三层白名单。
var (
	// 第一层：合法派生任何子进程的父进程。
	//
	// 这些进程本身就是"用来起别的东西"的：登录会话、作业调度、服务管理器。
	// 把它们放进白名单不会漏掉后门——后门真正的可疑点是**它自己被谁起了**，
	// 由别的规则负责；而不是"sshd 起了 bash"这件事。
	safeParentNames = map[string]bool{
		"init": true, "systemd": true, "systemd-udevd": true, "systemd-logind": true,
		"sshd": true, "login": true, "su": true, "sudo": true, "cron": true, "crond": true,
		"atd": true, "anacron": true, "agetty": true, "tmux": true, "screen": true,
		"bash": true, "sh": true, "dash": true, "zsh": true, "ksh": true,
		"containerd": true, "containerd-shim": true, "dockerd": true, "runc": true,
		"supervisord": true, "runsv": true, "runit": true, "s6-svscan": true,
	}

	// 第二层：子进程位于这些前缀下时不判。
	//
	// /usr/local/bin、/opt 是业务自己部署东西的地方，里面常有厂商自己编译的解释器；
	// 这些路径下的 sh 被 nginx 调起来可能是业务脚本，也可能真是后门——
	// 二元组这一路分辨不了，交由命令行规则与人工研判。
	safeChildPathPrefixes = []string{"/opt/", "/usr/local/", "/snap/", "/var/lib/docker/"}

	// 第三层：命令行里出现这些片段视为构建/自动化上下文。
	ciCtxMarkers = []string{
		"jenkins", "gitlab-runner", "gitlab_runner", "ansible", "salt-minion", "puppet",
		"teamcity", "bamboo", "drone", "/var/lib/jenkins", "/home/gitlab-runner",
		"npm run", "yarn ", "make -C", "gradle", "maven", "mvn ",
	}
)

// ChainDetector 维护跨轮次状态：进程链判定必须去重，否则同一个 nginx 每 10 秒
// 报一次它派生的那个长期存活 shell，一天就是 8640 条。
type ChainDetector struct {
	comm   *Comm
	logger *log.Logger

	mu      sync.Mutex
	seen    map[string]time.Time // key = ruleID|父pid|子pid
	total   int
	sent    int
	skipped int
	lastErr string
}

// chainSeenTTL 同一条 (规则, 父pid, 子pid) 的去重窗口。
//
// 取 6 小时而不是"永久"：一个被入侵的 nginx 工作进程会长期存活，
// 但这台机器可能在半天内被重装、被修复、或攻击者换了 payload 换了个子进程。
// 永久去重会让"修好之后又被打一次"永远不出现第二条——那是最需要看到的时候。
// 同时 6 小时也足够压住同一对进程的重复上报。
const chainSeenTTL = 6 * time.Hour

func newChainDetector(comm *Comm, logger *log.Logger) *ChainDetector {
	return &ChainDetector{comm: comm, logger: logger, seen: map[string]time.Time{}}
}

// ScanEntries 对一屏进程做一次链检测。调用方负责采集，本方法只做判定，
// 这样命令审计与链检测可以共用同一次 /proc 采集（见 main.go 的 PROC_SCAN 循环）。
func (c *ChainDetector) ScanEntries(ctx context.Context, entries []processEntry) []detection {
	if len(entries) == 0 {
		return nil
	}
	byPID := make(map[int]processEntry, len(entries))
	for _, p := range entries {
		byPID[p.PID] = p
	}

	var out []detection
	selfPID := os.Getpid()
	for _, p := range entries {
		if p.PID == selfPID {
			continue
		}
		parent, ok := byPID[p.PPID]
		if !ok || parent.PID == p.PID {
			// 父进程不在这一屏里：可能是轮询间隔内已退出，也可能是 1 号进程之前的早期进程。
			// 无从判定，跳过——不按 orphan 猜。
			continue
		}
		if c.whitelisted(parent, p) {
			continue
		}
		rule := matchChainRule(parent, p)
		if rule == nil {
			continue
		}
		key := rule.ID + "|" + strconv.Itoa(parent.PID) + "|" + strconv.Itoa(p.PID)
		if c.dup(key) {
			continue
		}
		d := buildChainDetection(rule, parent, p, byPID)
		out = append(out, d)
	}
	c.mu.Lock()
	c.total += len(out)
	c.mu.Unlock()
	return out
}

// Report 把检测发现发到服务端。走 DETECT 事件类型：只落 detection 表，不生成告警。
//
// 这是"只检测不告警"的执行点，不要改成 ALERT——服务端
// AlertService.receiveEvent 对 ALERT 会调 generateRuntimeAlert 直接落 alert 表，
// 那会立刻推翻用户明确要求的"先只看不打扰"。
func (c *ChainDetector) Report(ctx context.Context, items []detection) {
	for _, d := range items {
		payload := map[string]any{
			"type": d.Type, "severity": d.Severity, "rule_id": d.RuleID,
			"rule_name": d.RuleName, "mitre": d.Mitre, "summary": d.Summary,
			"parent": d.Parent, "process": d.Process, "user": d.User,
			"cmd": d.Cmd, "pid": d.PID, "chain": d.Chain,
			"timestamp": d.At,
		}
		if d.Extra != nil {
			payload["extra"] = d.Extra
		}
		c.comm.SendEvent(ctx, "DETECT", payload, "LOW")
		c.mu.Lock()
		c.sent++
		c.mu.Unlock()
		c.logger.Printf("检测发现[%s] %s 父=%s 子=%s", d.Severity, d.RuleName, parentName(d.Parent), processName(d.Process))
	}
}

func (c *ChainDetector) dup(key string) bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	now := time.Now()
	if at, ok := c.seen[key]; ok && now.Sub(at) < chainSeenTTL {
		c.skipped++
		return true
	}
	c.seen[key] = now
	// 顺手清理过期键：一台机器上长期运行的规则会不断累积，
	// 不清会随时间线性增长（虽然慢，但没有上限就是内存泄漏）。
	if len(c.seen) > 5000 {
		for k, at := range c.seen {
			if now.Sub(at) > chainSeenTTL {
				delete(c.seen, k)
			}
		}
	}
	return false
}

func (c *ChainDetector) Status() map[string]any {
	c.mu.Lock()
	defer c.mu.Unlock()
	out := map[string]any{
		"enabled":  true,
		"mode":     "detect_only",
		"matched":  c.total,
		"reported": c.sent,
		"deduped":  c.skipped,
		"rules":    len(chainRuleDefs),
	}
	if c.lastErr != "" {
		out["lastError"] = c.lastErr
	}
	return out
}

// whitelisted 三层白名单，任一层命中即跳过。
func (c *ChainDetector) whitelisted(parent, child processEntry) bool {
	if safeParentNames[strings.ToLower(parent.Name)] {
		return true
	}
	if child.Path != "" {
		for _, prefix := range safeChildPathPrefixes {
			if strings.HasPrefix(child.Path, prefix) {
				return true
			}
		}
	}
	hay := strings.ToLower(parent.Cmdline + " " + child.Cmdline)
	for _, m := range ciCtxMarkers {
		if strings.Contains(hay, m) {
			return true
		}
	}
	return false
}

// matchChainRule 在全部规则里找最严重的一条命中。
//
// 为什么取最严重而不是第一条：同一个进程对可能命中多条（nginx → bash 同时满足
// 第一条和"解释器内联"之外的规则），上报最严重的那条才不会让一条 CRITICAL
// 因为规则数组顺序靠后就降级成 HIGH。
func matchChainRule(parent, child processEntry) *chainRule {
	pids := procIdents(parent)
	cids := procIdents(child)
	var best *chainRule
	for i := range chainRuleDefs {
		r := &chainRuleDefs[i]
		if !overlaps(pids, r.Parents) || !overlaps(cids, r.Children) {
			continue
		}
		if !anyContains(parent.Cmdline, r.NeedParentCmd) {
			continue
		}
		if !anyContains(child.Cmdline, r.NeedChildCmd) {
			continue
		}
		if best == nil || levelOrder[r.Level] > levelOrder[best.Level] {
			best = r
		}
	}
	return best
}

// procIdents 返回可用于规则匹配的进程标识集合。
//
// comm 字段（/proc/<pid>/stat 的括号内部分）最多 15 字符，长名字会被内核截断；
// 而 cmdline 的第一个 token 是完整路径。两者都收进来取并集，
// 才能同时覆盖 `httpd.worker` 这种被截断的 comm 和 `/usr/sbin/httpd` 这种完整路径。
func procIdents(p processEntry) map[string]bool {
	out := map[string]bool{}
	if p.Name != "" {
		out[strings.ToLower(p.Name)] = true
	}
	if p.Path != "" {
		out[strings.ToLower(path.Base(p.Path))] = true
	}
	if p.Cmdline != "" {
		first := p.Cmdline
		if i := strings.IndexAny(first, " \t"); i > 0 {
			first = first[:i]
		}
		out[strings.ToLower(path.Base(first))] = true
		// busybox 系：comm 恒为 busybox，真正的程序名在第二个 token
		// （`busybox sh -c ...`）。不收这一条会让嵌入式系统上的 shell 全部漏判。
		if strings.EqualFold(path.Base(first), "busybox") {
			rest := strings.TrimSpace(strings.TrimPrefix(p.Cmdline, first))
			if i := strings.IndexAny(rest, " \t"); i > 0 {
				rest = rest[:i]
			}
			if rest != "" {
				out[strings.ToLower(path.Base(rest))] = true
			}
		}
	}
	return out
}

func overlaps(idents map[string]bool, want []string) bool {
	for _, w := range want {
		if idents[strings.ToLower(w)] {
			return true
		}
	}
	return false
}

// anyContains 空列表视为"不限定"，返回 true；非空时任一命中即 true。
func anyContains(hay string, needles []string) bool {
	if len(needles) == 0 {
		return true
	}
	low := strings.ToLower(hay)
	for _, n := range needles {
		if strings.Contains(low, strings.ToLower(n)) {
			return true
		}
	}
	return false
}

// buildChainDetection 组装检测发现，并上溯构造进程链。
func buildChainDetection(rule *chainRule, parent, child processEntry, byPID map[int]processEntry) detection {
	chain := buildChain(parent, child, byPID)
	summary := rule.Summary
	return detection{
		Type: "PROCESS_CHAIN", Severity: rule.Level,
		RuleID: rule.ID, RuleName: rule.Name, Mitre: rule.Mitre,
		Summary: summary,
		Parent:  strings.TrimSpace(parent.Name + " " + truncate(parent.Cmdline, 300)),
		Process: strings.TrimSpace(child.Name + " " + truncate(child.Cmdline, 300)),
		User:    child.Username, Cmd: truncate(child.Cmdline, 500),
		PID:   child.PID,
		Chain: chain,
		Extra: map[string]any{
			"parentPid": parent.PID, "childPid": child.PID,
			"parentPath": parent.Path, "childPath": child.Path,
			"parentUser": parent.Username,
		},
		At: isoTime(time.Now()),
	}
}

// buildChain 从子进程往上追到根，返回 [根, ..., 父, 子] 顺序的链。
//
// 深度上限：总共最多 5 层（子在最后、父在其前、再往上 3 层祖先）。
// 真实进程树可以有几十层（容器 + systemd + shell 包装脚本），
// 全画出来对研判没帮助，5 层已经能看出"是谁拉起来的"。
//
// visited 防环：ppid 理论上不可能成环，但 /proc 在进程退出瞬间可能读到不一致的
// 快照（父 pid 被回收后重用），不加防护会死循环把探针挂死。
func buildChain(parent, child processEntry, byPID map[int]processEntry) []map[string]any {
	rev := []processEntry{child, parent}
	visited := map[int]bool{child.PID: true, parent.PID: true}
	cur := parent
	for depth := 0; depth < 3; depth++ {
		gp, ok := byPID[cur.PPID]
		// 只拒绝 pid 0（swapper/idle，内核线程的父），**允许 pid 1（systemd/init）**。
		// 早先写成 `gp.PID <= 1`，结果链永远缺最顶层：页面上看到的是
		// 「dockerd → nginx → sh」，看起来像 dockerd 是根，
		// 实际真正的起因（systemd 起的 dockerd）被吞掉了——
		// 而"这是一条从 init 下来的正常服务链"与"这是个凭空冒出来的进程"
		// 正是研判时要区分的两件事。
		if !ok || visited[gp.PID] || gp.PID <= 0 {
			break
		}
		visited[gp.PID] = true
		rev = append(rev, gp)
		cur = gp
	}
	out := make([]map[string]any, 0, len(rev))
	for i := len(rev) - 1; i >= 0; i-- {
		p := rev[i]
		out = append(out, map[string]any{
			"pid": p.PID, "ppid": p.PPID, "name": p.Name,
			"user": p.Username, "path": p.Path,
			"cmdline": truncate(p.Cmdline, 300),
		})
	}
	return out
}

func parentName(s string) string {
	if i := strings.IndexAny(s, " \t"); i > 0 {
		return s[:i]
	}
	return s
}

func processName(s string) string { return parentName(s) }
