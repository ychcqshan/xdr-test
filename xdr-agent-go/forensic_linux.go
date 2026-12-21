package main

// Linux 专属取证维度。
//
// 与 Windows 的差异不是"少几个注册表项"，而是排查面完全不同：
//   - Windows 看 Run 键 / WMI 订阅 / 计划任务；
//   - Linux 看 systemd 单元、cron、内核模块、SUID、sudoers、SSH 配置、auth.log。
//
// 这里补齐 Linux 有而原实现缺失的四块：内核模块、SUID/SGID 提权面、sudo 授权面、
// SSH 登录面。缺失时不算异常，但会让"没有痕迹"和"没有采"无法区分，
// 所以每一项都带 reason（采不到的原因），由前端与健康度如实呈现。

import (
	"os"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

// ---------- 内核模块 ----------

// kernelModuleRisk 是内核态 rootkit 的典型特征：模块名伪装成驱动、来源不在 /lib/modules 下。
var kernelModuleRisk = []string{"hide", "rootkit", "diamorphine", "knark", "adore", "suterusu", "azazel"}

// collectKernelModules 读 /proc/modules，标注可疑项。
//
// 为什么值得单列：用户态工具（ps/top/ls）都看不到内核态隐藏，而 Linux 上有大量
// 现成 rootkit 就是以 LKM 形式落地的。这一项是 Windows 侧完全没有对应物的维度。
func collectKernelModules() ([]map[string]any, string) {
	out := []map[string]any{}
	b, err := os.ReadFile("/proc/modules")
	if err != nil {
		return out, "/proc/modules 不可读（容器内常见，属正常降级）"
	}
	// 已知模块清单：/lib/modules/<kernel>/modules.dep 里出现过的名字视为"发行版自带"
	known := knownModuleNames()
	for _, line := range strings.Split(string(b), "\n") {
		fields := strings.Fields(line)
		if len(fields) < 3 {
			continue
		}
		name := fields[0]
		size, _ := strconv.ParseInt(fields[1], 10, 64)
		refCount, _ := strconv.Atoi(fields[2])
		deps := ""
		if len(fields) >= 4 && fields[3] != "-" {
			deps = fields[3]
		}
		lower := strings.ToLower(name)
		suspicious := false
		reason := ""
		for _, kw := range kernelModuleRisk {
			if strings.Contains(lower, kw) {
				suspicious = true
				reason = "模块名命中 rootkit 特征: " + kw
				break
			}
		}
		// 不在发行版模块清单里 + 无依赖 + 有引用计数异常，是外挂模块的典型画像
		if !suspicious && len(known) > 0 && !known[name] {
			suspicious = true
			reason = "模块不在发行版 /lib/modules 清单内（可能为手工 insmod 加载）"
		}
		out = append(out, map[string]any{
			"key": "kernel_module", "name": name, "size": size,
			"refCount": refCount, "dependencies": deps,
			"isSuspicious": suspicious, "reason": reason,
		})
		if len(out) >= 300 {
			break
		}
	}
	sort.Slice(out, func(i, j int) bool {
		si, _ := out[i]["isSuspicious"].(bool)
		sj, _ := out[j]["isSuspicious"].(bool)
		if si != sj {
			return si
		}
		return strings.Compare(out[i]["name"].(string), out[j]["name"].(string)) < 0
	})
	if len(out) == 0 {
		return out, "/proc/modules 为空"
	}
	return out, ""
}

// knownModuleNames 从 modules.dep 提取发行版自带模块名。
// 拿不到时返回空集合，调用方据此跳过"未知模块"判定——宁可漏判，也不要把
// 精简系统里正常的手工模块全标成可疑（那会让这一项直接失去信噪比）。
func knownModuleNames() map[string]bool {
	known := map[string]bool{}
	kernel := readFileTrim("/proc/sys/kernel/osrelease")
	if kernel == "" {
		return known
	}
	base := filepath.Join("/lib/modules", kernel)
	for _, name := range []string{"modules.dep", "modules.dep.bin"} {
		p := filepath.Join(base, name)
		if name == "modules.dep.bin" {
			continue // 二进制格式不值得解析，文本版一定同时存在
		}
		for _, line := range readLines(p, 20000) {
			idx := strings.Index(line, ":")
			if idx <= 0 {
				continue
			}
			// 同一行左边可能有多个模块（modules.dep 左侧单一，但 modules.alias 不是）
			for _, m := range strings.Fields(line[:idx]) {
				known[strings.TrimSuffix(filepath.Base(m), ".ko")] = true
				known[filepath.Base(m)] = true
			}
			// 右侧依赖列表也视为已知
			for _, m := range strings.Fields(line[idx+1:]) {
				known[strings.TrimSuffix(filepath.Base(m), ".ko")] = true
				known[filepath.Base(m)] = true
			}
		}
		if len(known) > 0 {
			break
		}
	}
	return known
}

// ---------- SUID / SGID ----------

// suidScanDirs 是提权面排查的范围。
// 不扫 / 全盘：一台正常服务器有几十万个文件，全盘 stat 会跑几分钟并顶满取证超时。
// 选的这些目录覆盖了"落地二进制"的全部常见位置。
var suidScanDirs = []string{"/usr/bin", "/usr/sbin", "/bin", "/sbin", "/usr/local/bin", "/usr/local/sbin", "/opt", "/tmp", "/var/tmp", "/dev/shm"}

// suidTrustedPrefixes 内的 SUID 文件属于发行版正常产物（sudo/passwd/mount 等），只盘点不告警。
var suidTrustedPrefixes = []string{"/usr/bin/", "/usr/sbin/", "/bin/", "/sbin/"}

// collectSuidFiles 扫描 SUID/SGID 文件。
//
// 判定逻辑刻意保守：
//   - /tmp /var/tmp /dev/shm /home /opt 下出现 SUID → 高危（正常人不会这么装）；
//   - 属主不是 root 的 SUID → 高危（提权面被普通用户控制）；
//   - 其余仅盘点，不加告警。这样运维看到的就是"真正该看的几条"，不是几百条系统自带。
func collectSuidFiles() ([]map[string]any, string) {
	out := []map[string]any{}
	degraded := ""
	for _, dir := range suidScanDirs {
		entries, err := os.ReadDir(dir)
		if err != nil {
			continue
		}
		for _, de := range entries {
			full := filepath.Join(dir, de.Name())
			info, err := os.Lstat(full)
			if err != nil {
				continue
			}
			mode := info.Mode()
			if mode&os.ModeSymlink != 0 || mode.IsDir() {
				continue
			}
			isSuid := mode&os.ModeSetuid != 0
			isSgid := mode&os.ModeSetgid != 0
			if !isSuid && !isSgid {
				continue
			}
			owner := fileOwner(info)
			trusted := false
			for _, p := range suidTrustedPrefixes {
				if strings.HasPrefix(full, p) {
					trusted = true
					break
				}
			}
			suspicious := false
			reason := ""
			if !trusted {
				suspicious = true
				reason = "SUID/SGID 二进制位于非标准目录（" + dir + "），常见于提权后门"
			} else if owner != "" && owner != "root" {
				suspicious = true
				reason = "SUID 文件属主为 " + owner + "（非 root），提权面可被普通用户控制"
			}
			perm := "SUID"
			if isSgid && !isSuid {
				perm = "SGID"
			}
			out = append(out, map[string]any{
				"key": "suid_binary", "path": full, "name": de.Name(),
				"permission": perm, "owner": owner,
				"modTime": isoTime(info.ModTime()), "size": info.Size(),
				"isSuspicious": suspicious, "reason": reason,
			})
			if len(out) >= 400 {
				degraded = "SUID 扫描达到 400 条上限，结果已截断"
				break
			}
		}
		if len(out) >= 400 {
			break
		}
	}
	return out, degraded
}

// fileOwner 从 syscall.Stat_t 取 UID 并映射回用户名。
func fileOwner(info os.FileInfo) string {
	sys, ok := info.Sys().(*syscall.Stat_t)
	if !ok {
		return ""
	}
	uid := int(sys.Uid)
	if uid == 0 {
		return "root"
	}
	if uidMapByInt()[uid] != "" {
		return uidMapByInt()[uid]
	}
	return strconv.Itoa(uid)
}

// uidMapByInt 是 uidMap() 的整数键版本；每次扫描只算一次，避免上千次 /etc/passwd 解析。
var uidMapOnce sync.Once
var uidNames map[int]string

func uidMapByInt() map[int]string {
	uidMapOnce.Do(func() {
		uidNames = map[int]string{}
		for _, line := range readLines("/etc/passwd", 5000) {
			parts := strings.Split(line, ":")
			if len(parts) < 3 {
				continue
			}
			if uid, err := strconv.Atoi(parts[2]); err == nil {
				uidNames[uid] = parts[0]
			}
		}
	})
	return uidNames
}

// ---------- sudo 授权面 ----------

// sudoersLineSuspicious 判定一条 sudoers 授权是否构成"高权限面"。
//
// 判定口径刻意宽：只要是 ALL 授权或 NOPASSWD，都算需要关注的项。
// 理由——取证报告的价值在于"把该看的都摆出来"，而不是替运维判定"这个 ALL 大概没问题"。
// 漏判的代价（后门账号藏在一堆授权里没被看到）远大于多判的代价（多看两行）。
func sudoersLineSuspicious(line string) bool {
	t := strings.TrimSpace(line)
	if t == "" || strings.HasPrefix(t, "#") || strings.HasPrefix(t, "Defaults") {
		return false
	}
	lower := strings.ToLower(t)
	if strings.Contains(lower, "nopasswd") {
		return true
	}
	compact := strings.ReplaceAll(strings.ReplaceAll(t, " ", ""), "\t", "")
	return strings.Contains(compact, "ALL=(ALL)ALL") ||
		strings.Contains(compact, "ALL=(ALL:ALL)ALL") ||
		strings.Contains(compact, "ALL=(root)ALL")
}

// collectSudoers 解析 /etc/sudoers 与 /etc/sudoers.d/*，找 NOPASSWD 与通配授权。
//
// 为什么必须查：一个被加入 sudoers 的普通账号 = 永久 root，
// 而且它不在 /etc/passwd 的 UID 上体现，单看账号清单完全看不出来。
func collectSudoers() ([]map[string]any, string) {
	out := []map[string]any{}
	paths := []string{"/etc/sudoers"}
	if m, _ := filepath.Glob("/etc/sudoers.d/*"); len(m) > 0 {
		paths = append(paths, m...)
	}
	found := false
	for _, p := range paths {
		lines := readLines(p, 500)
		if len(lines) == 0 {
			continue
		}
		found = true
		for _, raw := range lines {
			t := strings.TrimSpace(raw)
			if t == "" || strings.HasPrefix(t, "#") || strings.HasPrefix(t, "Defaults") {
				continue
			}
			lower := strings.ToLower(t)
			suspicious := sudoersLineSuspicious(t)
			// isSuspicious 为 true 时 reason 必须非空：前端把它当作"为什么可疑"的展示内容，
			// 空字符串会渲染成一个只有红色标记、没有任何解释的条目，反而让人误以为页面坏了。
			reason := ""
			if strings.Contains(lower, "nopasswd") {
				reason = "配置了 NOPASSWD（免密 sudo），获得该权限的账号可无口令提权"
			} else if suspicious {
				reason = "该账号获得全权 sudo（可切换到任意用户执行任意命令），需确认是否为预期授权"
			}
			out = append(out, map[string]any{
				"key": "sudoers_entry", "file": p, "value": truncate(t, 400),
				"isSuspicious": suspicious, "reason": reason,
			})
			if len(out) >= 200 {
				return out, "sudoers 条目达到 200 条上限，结果已截断"
			}
		}
	}
	if !found {
		return out, "未找到 /etc/sudoers（可能未安装 sudo，或权限不足）"
	}
	return out, ""
}

// ---------- SSH 配置 ----------

// collectSSHConfig 提取影响远程登录面的关键项。
//
// 这不是"合规检查"的重复：合规项走的是静态标准对照，这里是把实际生效值
// 摆到取证报告里，让运维在同一个页面就能回答"这台机器能不能用口令 root 登录"。
func collectSSHConfig() ([]map[string]any, string) {
	out := []map[string]any{}
	p := "/etc/ssh/sshd_config"
	if _, err := os.Stat(p); err != nil {
		return out, "未找到 sshd_config（可能未安装 OpenSSH Server）"
	}
	risky := map[string]string{
		"permitrootlogin":        "yes",
		"passwordauthentication": "yes",
		"permitemptypasswords":   "yes",
		"pubkeyauthentication":   "no",
		"protocol":               "1",
	}
	seen := map[string]string{}
	for _, raw := range readLines(p, 2000) {
		t := strings.TrimSpace(raw)
		if t == "" || strings.HasPrefix(t, "#") {
			continue
		}
		fields := strings.Fields(t)
		if len(fields) < 2 {
			continue
		}
		key := strings.ToLower(fields[0])
		val := strings.ToLower(fields[1])
		if _, ok := risky[key]; !ok {
			continue
		}
		seen[key] = val
		suspicious := risky[key] == val
		reason := ""
		if suspicious {
			reason = "该项取值为 " + fields[1] + "，削弱远程登录防护"
		}
		out = append(out, map[string]any{
			"key": "ssh_config", "name": fields[0], "value": fields[1],
			"isSuspicious": suspicious, "reason": reason,
		})
	}
	// 显式未配置的项：sshd 默认值本身就有风险，必须点出来而不是"没看到就不管"
	for key, badVal := range risky {
		if _, ok := seen[key]; ok {
			continue
		}
		out = append(out, map[string]any{
			"key": "ssh_config", "name": key, "value": "（未显式配置，使用 sshd 默认值）",
			"isSuspicious": false,
			"reason":       "未显式声明；若默认生效为 " + badVal + " 则存在风险，建议显式配置",
		})
	}
	sort.Slice(out, func(i, j int) bool {
		return strings.Compare(out[i]["name"].(string), out[j]["name"].(string)) < 0
	})
	return out, ""
}

// ---------- 登录失败爆破 ----------

// authLogCandidates 覆盖 Debian 系（auth.log）与 RHEL/麒麟系（secure）。
var authLogCandidates = []string{
	"/var/log/auth.log",
	"/var/log/secure",
	"/var/log/auth.log.1",
	"/var/log/secure-1",
}

// collectLoginFailures 统计登录失败来源。
//
// 判据是"按来源 IP 聚合后的次数"而不是单条失败：单条失败连打错密码都算，
// 全列出来每天上千条，等于没有信息。聚合到 10 次以上才是暴力破解的画像。
func collectLoginFailures() ([]map[string]any, string) {
	out := []map[string]any{}
	type stat struct {
		count    int
		users    map[string]bool
		lastSeen time.Time
	}
	byIP := map[string]*stat{}
	source := ""
	for _, p := range authLogCandidates {
		if _, err := os.Stat(p); err != nil {
			continue
		}
		lines := readLines(p, 50000)
		if len(lines) == 0 {
			continue
		}
		if source == "" {
			source = p
		}
		for _, line := range lines {
			lower := strings.ToLower(line)
			if !strings.Contains(lower, "failed password") &&
				!strings.Contains(lower, "invalid user") &&
				!strings.Contains(lower, "authentication failure") {
				continue
			}
			ip := extractIPv4(line)
			if ip == "" || ip == "127.0.0.1" {
				continue
			}
			s, ok := byIP[ip]
			if !ok {
				s = &stat{users: map[string]bool{}}
				byIP[ip] = s
			}
			s.count++
			if u := extractLoginUser(line); u != "" {
				s.users[u] = true
			}
			if t := parseSyslogTime(line); !t.IsZero() {
				s.lastSeen = t
			}
		}
	}
	if source == "" {
		return out, "未找到 auth.log / secure（日志轮转清理或权限不足），无法统计爆破尝试"
	}
	ips := make([]string, 0, len(byIP))
	for ip := range byIP {
		ips = append(ips, ip)
	}
	sort.Slice(ips, func(i, j int) bool { return byIP[ips[i]].count > byIP[ips[j]].count })
	for _, ip := range ips {
		s := byIP[ip]
		if s.count < 10 {
			continue
		}
		users := make([]string, 0, len(s.users))
		for u := range s.users {
			users = append(users, u)
		}
		sort.Strings(users)
		last := ""
		if !s.lastSeen.IsZero() {
			last = isoTime(s.lastSeen)
		}
		out = append(out, map[string]any{
			"key": "login_bruteforce", "sourceIp": ip, "failCount": s.count,
			"targetUsers": strings.Join(users, ","), "lastSeen": last,
			"isSuspicious": true,
			"reason":       "同一来源登录失败 " + strconv.Itoa(s.count) + " 次，疑似暴力破解",
		})
		if len(out) >= 50 {
			break
		}
	}
	return out, ""
}

// extractIPv4 从 syslog 行里抠出第一个像 IP 的字段（跳过时间戳里的数字）。
func extractIPv4(line string) string {
	for _, f := range strings.Fields(line) {
		f = strings.Trim(f, ",;:()[]")
		parts := strings.Split(f, ".")
		if len(parts) != 4 {
			continue
		}
		ok := true
		nums := make([]int, 4)
		for i, p := range parts {
			n, err := strconv.Atoi(p)
			if err != nil || n < 0 || n > 255 {
				ok = false
				break
			}
			nums[i] = n
		}
		if !ok {
			continue
		}
		return f
	}
	return ""
}

// extractLoginUser 从 "Failed password for root from ..." / "Invalid user admin from ..." 里取用户名。
func extractLoginUser(line string) string {
	for _, marker := range []string{" for invalid user ", " for ", " user "} {
		idx := strings.Index(line, marker)
		if idx < 0 {
			continue
		}
		rest := strings.TrimSpace(line[idx+len(marker):])
		fields := strings.Fields(rest)
		if len(fields) == 0 {
			continue
		}
		u := strings.Trim(fields[0], ",;")
		if u == "" || u == "from" {
			continue
		}
		return u
	}
	return ""
}

// parseSyslogTime 解析 "Dec 21 13:45:01" 形式的 syslog 时间戳（无年份，按当前年补）。
func parseSyslogTime(line string) time.Time {
	fields := strings.Fields(line)
	if len(fields) < 3 {
		return time.Time{}
	}
	// 形如 Mon DD HH:MM:SS；某些是 ISO8601，先在整行里试 ISO
	if t, err := time.Parse("2006-01-02T15:04:05", fields[0]); err == nil {
		return t
	}
	year := time.Now().Year()
	for i := 0; i+2 < len(fields); i++ {
		ts := fields[i] + " " + fields[i+1] + " " + fields[i+2]
		if t, err := time.Parse("Jan 2 15:04:05 2006", ts+" "+strconv.Itoa(year)); err == nil {
			// 跨年边界：解析结果比现在还晚 1 天以上，说明是去年的日志
			if t.After(time.Now().Add(24 * time.Hour)) {
				t = t.AddDate(-1, 0, 0)
			}
			return t
		}
	}
	return time.Time{}
}
