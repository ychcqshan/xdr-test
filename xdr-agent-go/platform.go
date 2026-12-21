package main

import (
	"bufio"
	"net"
	"os"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"syscall"
)

type OSInfo struct {
	OsType       string `json:"osType"`
	OsVersion    string `json:"osVersion"`
	OsPrettyName string `json:"osPrettyName"`
	Kernel       string `json:"kernel"`
	Arch         string `json:"cpuArch"`
	DistroID     string `json:"distroId"`
	Hostname     string `json:"hostname"`
}

func parseOSRelease(path string) map[string]string {
	out := map[string]string{}
	f, err := os.Open(path)
	if err != nil {
		return out
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		parts := strings.SplitN(line, "=", 2)
		if len(parts) != 2 {
			continue
		}
		out[strings.TrimSpace(parts[0])] = strings.Trim(strings.TrimSpace(parts[1]), `"'`)
	}
	return out
}

func normalizeArch(goarch string) string {
	switch goarch {
	case "amd64":
		return "x86_64"
	case "arm64":
		return "arm64"
	case "loong64":
		return "loongarch64"
	case "386":
		return "x86"
	default:
		return goarch
	}
}

func mapOSType(rel map[string]string) (string, string) {
	rawID := strings.TrimSpace(rel["ID"])
	id := strings.ToLower(rawID)
	like := strings.ToLower(rel["ID_LIKE"])
	// name 也参与判定：老麒麟的 release 文件里只有 NAME="Kylin Linux Advanced Server"，
	// 没有规范的 ID 字段，只能靠名称兜底。
	name := strings.ToLower(rel["NAME"] + " " + rel["PRETTY_NAME"] + " " + rel["DISTRIB_ID"])
	// 对外返回发行版原始 ID（openEuler 而非 openeuler），大小写是发行版自身的写法，
	// 下游按 ID 做展示或匹配时不该被我们改写过。
	outID := rawID
	switch {
	case id == "kylin" || id == "neokylin" || strings.Contains(like, "kylin") ||
		strings.Contains(name, "kylin") || strings.Contains(name, "麒麟"):
		if outID == "" {
			outID = "kylin"
		}
		return "KYLIN", outID
	case id == "uos" || id == "deepin" || id == "uniontech" || strings.Contains(like, "uos") || strings.Contains(like, "deepin"):
		return "UOS", outID
	case id == "openeuler" || id == "euler" || id == "euleros" || strings.Contains(id, "euler") || strings.Contains(like, "euler"):
		return "EULER", outID
	case id != "":
		return "LINUX", outID
	default:
		return "LINUX", ""
	}
}

// releaseFiles 是发行版信息的候选来源，按优先级排列。
//
// 为什么不能只读 /etc/os-release：银河麒麟 V10 的部分版本（服务器版、早期 SP）
// 只提供 /etc/kylin-release 与 /etc/redhat-release，没有 os-release。
// 只读一个文件时 osType 会退化成 LINUX、版本号会变成内核版本，后果是：
//   - 资产页系统一栏显示错乱，运维无法确认装的是什么系统；
//   - 按 OS 类型分流的策略/合规基线匹配不上（基线对 KYLIN 有单独条目）；
//   - 升级包等按 osType 分发的逻辑失效。
// 这些都不报错，只是"静默走错分支"，事后极难归因，所以必须多路兜底。
var releaseFiles = []string{
	"/etc/os-release",
	"/usr/lib/os-release",
	"/etc/kylin-release",
	"/etc/neokylin-release",
	"/etc/redhat-release",
	"/etc/system-release",
	"/etc/lsb-release",
}

// parseReleaseFile 兼容两种格式：
//   - key=value（os-release / lsb-release）
//   - 裸文本一行（kylin-release / redhat-release，如 "Kylin Linux Advanced Server release V10 (Sword)"）
// 裸文本会被塞进 PRETTY_NAME / NAME，供 mapOSType 用名称兜底识别。
func parseReleaseFile(path string) map[string]string {
	kv := parseOSRelease(path)
	if len(kv) > 0 {
		return kv
	}
	raw := strings.TrimSpace(readFileTrim(path))
	if raw == "" {
		return map[string]string{}
	}
	line := strings.SplitN(raw, "\n", 2)[0]
	out := map[string]string{"NAME": strings.TrimSpace(line), "PRETTY_NAME": strings.TrimSpace(line)}
	// 从裸文本里抠版本号："... release V10 (Sword)" / "... 7.9 (Maipo)"
	if m := releaseVersionRe.FindStringSubmatch(line); len(m) > 1 {
		out["VERSION_ID"] = m[1]
	}
	return out
}

var releaseVersionRe = regexp.MustCompile(`(?i)(?:release|version)?\s*([Vv]?\d+(?:\.\d+)*)`)

// loadReleaseFrom 从给定路径列表合并发行版信息（先到的不被覆盖）。
// 抽成可传路径的版本，是为了能用假 release 文件做单元测试——
// 麒麟适配的坑几乎全在"文件长什么样"上，不测就等于没做。
func loadReleaseFrom(paths []string) map[string]string {
	merged := map[string]string{}
	for _, p := range paths {
		kv := parseReleaseFile(p)
		for k, v := range kv {
			if _, exists := merged[k]; !exists && strings.TrimSpace(v) != "" {
				merged[k] = v
			}
		}
	}
	return merged
}

// loadRelease 依次尝试各候选文件，合并结果（先到的不被覆盖）。
func loadRelease() map[string]string {
	return loadReleaseFrom(releaseFiles)
}

// buildOSInfo 由合并后的 release 信息构造 OSInfo，便于单测直接断言。
func buildOSInfo(rel map[string]string) OSInfo {
	osType, id := mapOSType(rel)
	ver := strings.TrimSpace(rel["VERSION_ID"])
	if ver == "" {
		// VERSION 常是 "7 (Core)" 这种带括号的描述，只取开头的数字部分
		if m := releaseVersionRe.FindStringSubmatch(rel["VERSION"]); len(m) > 1 {
			ver = m[1]
		}
	}
	if ver == "" {
		if b, err := os.ReadFile("/proc/sys/kernel/osrelease"); err == nil {
			ver = strings.TrimSpace(string(b))
		}
	}
	pretty := rel["PRETTY_NAME"]
	if pretty == "" {
		pretty = rel["NAME"]
	}
	host, _ := os.Hostname()
	kernel := ""
	if b, err := os.ReadFile("/proc/sys/kernel/osrelease"); err == nil {
		kernel = strings.TrimSpace(string(b))
	}
	return OSInfo{
		OsType:       osType,
		OsVersion:    ver,
		OsPrettyName: pretty,
		Kernel:       kernel,
		Arch:         normalizeArch(runtime.GOARCH),
		DistroID:     id,
		Hostname:     host,
	}
}

func getOSInfo() OSInfo {
	return buildOSInfo(loadRelease())
}

func hasRawSocketCapability() bool {
	// 试开一个 AF_PACKET 原始套接字验证 CAP_NET_RAW；失败只说明流量采集不可用。
	fd, err := syscall.Socket(syscall.AF_PACKET, syscall.SOCK_RAW|syscall.SOCK_CLOEXEC, int(htons(0x0003)))
	if err != nil {
		return false
	}
	syscall.Close(fd)
	return true
}

func capabilities() map[string]any {
	info := getOSInfo()
	raw := os.Geteuid() == 0 || hasRawSocketCapability()
	// 命令审计能力必须按"能否真正读到审计流"判定，不能只看 /etc/audit 目录在不在：
	// 目录存在但 audit.log 不可读时，前端会以为有命令行审计，实际一条都没有，
	// 排查时表现为"这台机器没有任何命令记录"，比明确显示降级更误导。
	support := detectAuditSupport()
	commandAudit := "process_only"
	if support.Available {
		commandAudit = "auditd"
	}
	caps := map[string]any{
		"os":           "linux",
		"osType":       info.OsType,
		"osVersion":    info.OsVersion,
		"kernel":       info.Kernel,
		"arch":         info.Arch,
		"traffic":      raw,
		"usbControl":   false,
		"securityLog":  raw,
		"commandAudit": commandAudit,
		"auditd":       support.Available,
		"root":         os.Geteuid() == 0,
		"capNetRaw":    raw,
	}
	if support.Reason != "" {
		caps["auditdReason"] = support.Reason
	}
	return caps
}

func primaryIPAndMAC() (string, string) {
	ifaces, err := net.Interfaces()
	if err != nil {
		return "127.0.0.1", "00:00:00:00:00:00"
	}
	ip, mac := "127.0.0.1", "00:00:00:00:00:00"
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, addr := range addrs {
			var v4 net.IP
			switch a := addr.(type) {
			case *net.IPNet:
				v4 = a.IP.To4()
			case *net.IPAddr:
				v4 = a.IP.To4()
			}
			if v4 != nil && !v4.IsLoopback() {
				ip = v4.String()
				mac = strings.ToUpper(iface.HardwareAddr.String())
				if mac == "" {
					mac = "00:00:00:00:00:00"
				}
				return ip, mac
			}
		}
	}
	return ip, mac
}

func memTotalBytes() uint64 {
	f, err := os.Open("/proc/meminfo")
	if err != nil {
		return 0
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		line := sc.Text()
		if strings.HasPrefix(line, "MemTotal:") {
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				if kb, err := strconv.ParseUint(fields[1], 10, 64); err == nil {
					return kb * 1024
				}
			}
		}
	}
	return 0
}
