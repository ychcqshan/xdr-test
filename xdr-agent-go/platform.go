package main

import (
	"bufio"
	"net"
	"os"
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
	id := strings.ToLower(rel["ID"])
	like := strings.ToLower(rel["ID_LIKE"])
	switch {
	case id == "kylin" || strings.Contains(like, "kylin"):
		return "KYLIN", id
	case id == "uos" || id == "deepin" || id == "uniontech" || strings.Contains(like, "uos") || strings.Contains(like, "deepin"):
		return "UOS", id
	case id == "openeuler" || id == "euler" || id == "euleros" || strings.Contains(id, "euler") || strings.Contains(like, "euler"):
		return "EULER", id
	case id != "":
		return "LINUX", id
	default:
		return "LINUX", ""
	}
}

func getOSInfo() OSInfo {
	rel := parseOSRelease("/etc/os-release")
	osType, id := mapOSType(rel)
	ver := rel["VERSION_ID"]
	if ver == "" {
		ver = rel["VERSION"]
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
	auditAvailable := false
	for _, p := range []string{"/var/log/audit/audit.log", "/etc/audit"} {
		if _, err := os.Stat(p); err == nil {
			auditAvailable = true
			break
		}
	}
	return map[string]any{
		"os":            "linux",
		"osType":        info.OsType,
		"osVersion":     info.OsVersion,
		"kernel":        info.Kernel,
		"arch":          info.Arch,
		"traffic":       raw,
		"usbControl":    false,
		"securityLog":   raw,
		"commandAudit":  map[bool]string{true: "auditd", false: "process_only"}[auditAvailable],
		"auditd":        auditAvailable,
		"root":          os.Geteuid() == 0,
		"capNetRaw":     raw,
	}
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
