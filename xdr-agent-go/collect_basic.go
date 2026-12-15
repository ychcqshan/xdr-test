package main

import (
	"bufio"
	"context"
	"encoding/binary"
	"encoding/hex"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
)

// ---------- 通用辅助 ----------

func readFileTrim(path string) string {
	b, err := os.ReadFile(path)
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

func execText(timeout time.Duration, name string, args ...string) (string, error) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	cmd := exec.CommandContext(ctx, name, args...)
	out, err := cmd.Output()
	if err != nil {
		return string(out), err
	}
	return string(out), nil
}

func isoTime(t time.Time) string {
	return t.Format("2006-01-02T15:04:05")
}

func bootTime() time.Time {
	f, err := os.Open("/proc/stat")
	if err != nil {
		return time.Time{}
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		fields := strings.Fields(sc.Text())
		if len(fields) >= 2 && fields[0] == "btime" {
			if sec, err := strconv.ParseInt(fields[1], 10, 64); err == nil {
				return time.Unix(sec, 0)
			}
		}
	}
	return time.Time{}
}

var clockTicks = 100.0
var pageSize = int64(os.Getpagesize())

// ---------- 进程采集 ----------

type ProcessCollector struct {
	mu    sync.Mutex
	prev  map[int]cpuSample
	primed bool
}

type cpuSample struct {
	ticks int64
	at    time.Time
}

type processEntry struct {
	PID         int     `json:"pid"`
	PPID        int     `json:"ppid"`
	Name        string  `json:"name"`
	CreateTime  string  `json:"createTime"`
	Username    string  `json:"username"`
	CPUPercent  float64 `json:"cpuPercent"`
	MemoryPct   float64 `json:"memoryPercent"`
	Path        string  `json:"path"`
	Cmdline     string  `json:"cmdline"`
}

func newProcessCollector() *ProcessCollector {
	return &ProcessCollector{prev: map[int]cpuSample{}}
}

func uidMap() map[int]string {
	out := map[int]string{}
	f, err := os.Open("/etc/passwd")
	if err != nil {
		return out
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	for sc.Scan() {
		parts := strings.Split(sc.Text(), ":")
		if len(parts) >= 3 {
			if uid, err := strconv.Atoi(parts[2]); err == nil {
				out[uid] = parts[0]
			}
		}
	}
	return out
}

func parseProcStat(path string) (name string, ppid int, utime, stime int64, startTicks int64, rssPages int64, ok bool) {
	b, err := os.ReadFile(path)
	if err != nil {
		return
	}
	s := string(b)
	open := strings.Index(s, "(")
	closeIdx := strings.LastIndex(s, ")")
	if open < 0 || closeIdx < 0 || closeIdx <= open {
		return
	}
	name = s[open+1 : closeIdx]
	rest := strings.Fields(strings.TrimSpace(s[closeIdx+1:]))
	// rest[0] = state (field 3); field N index = N-3
	if len(rest) < 20 {
		return
	}
	ppid, _ = strconv.Atoi(rest[1])
	utime, _ = strconv.ParseInt(rest[11], 10, 64)
	stime, _ = strconv.ParseInt(rest[12], 10, 64)
	startTicks, _ = strconv.ParseInt(rest[19], 10, 64)
	if len(rest) >= 22 {
		rssPages, _ = strconv.ParseInt(rest[21], 10, 64)
	}
	ok = true
	return
}

func processUID(pid int) int {
	b, err := os.ReadFile(fmt.Sprintf("/proc/%d/status", pid))
	if err != nil {
		return 0
	}
	for _, line := range strings.Split(string(b), "\n") {
		if strings.HasPrefix(line, "Uid:") {
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				if v, err := strconv.Atoi(fields[1]); err == nil {
					return v
				}
			}
		}
	}
	return 0
}

func (c *ProcessCollector) Collect() ([]processEntry, error) {
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return nil, err
	}
	now := time.Now()
	boot := bootTime()
	users := uidMap()
	totalMem := memTotalBytes()
	prev := map[int]cpuSample{}
	out := make([]processEntry, 0, 256)
	clkTck := clockTicks
	if clkTck <= 0 {
		clkTck = 100
	}
	c.mu.Lock()
	oldPrev := c.prev
	primed := c.primed
	c.mu.Unlock()

	for _, de := range entries {
		if !de.IsDir() {
			continue
		}
		pid, err := strconv.Atoi(de.Name())
		if err != nil || pid <= 0 {
			continue
		}
		name, ppid, utime, stime, startTicks, rssPages, ok := parseProcStat(fmt.Sprintf("/proc/%d/stat", pid))
		if !ok {
			continue
		}
		ticks := utime + stime
		cpu := 0.0
		if primed {
			if old, exists := oldPrev[pid]; exists && now.After(old.at) {
				elapsed := now.Sub(old.at).Seconds()
				if elapsed > 0 {
					cpu = float64(ticks-old.ticks) / clkTck / elapsed * 100
					if cpu < 0 {
						cpu = 0
					}
				}
			}
		}
		prev[pid] = cpuSample{ticks: ticks, at: now}

		cmdline := ""
		if b, err := os.ReadFile(fmt.Sprintf("/proc/%d/cmdline", pid)); err == nil && len(b) > 0 {
			cmdline = strings.ReplaceAll(strings.TrimRight(string(b), "\x00"), "\x00", " ")
		}
		exe, _ := os.Readlink(fmt.Sprintf("/proc/%d/exe", pid))
		if strings.HasSuffix(exe, " (deleted)") {
			exe = strings.TrimSuffix(exe, " (deleted)")
		}
		uid := processUID(pid)
		memPct := 0.0
		if totalMem > 0 && rssPages > 0 {
			memPct = float64(rssPages*pageSize) / float64(totalMem) * 100
		}
		created := ""
		if !boot.IsZero() {
			created = isoTime(boot.Add(time.Duration(float64(startTicks)/clkTck*float64(time.Second))))
		}
		out = append(out, processEntry{
			PID: pid, PPID: ppid, Name: name, CreateTime: created,
			Username: users[uid], CPUPercent: round2(cpu), MemoryPct: round2(memPct),
			Path: exe, Cmdline: cmdline,
		})
	}
	c.mu.Lock()
	c.prev = prev
	c.primed = true
	c.mu.Unlock()
	sort.Slice(out, func(i, j int) bool { return out[i].PID < out[j].PID })
	return out, nil
}

func round2(v float64) float64 {
	return float64(int64(v*100+0.5)) / 100
}

// ---------- 主机采集 ----------

type HostCollector struct{}

func (HostCollector) Collect() (map[string]any, []string) {
	degraded := []string{}
	cpu := map[string]any{
		"brand": "", "arch": normalizeArch(getOSInfo().Arch), "physical_cores": 0,
		"total_cores": 0, "freq_mhz": 0,
	}
	// cpuinfo
	if b, err := os.ReadFile("/proc/cpuinfo"); err == nil {
		maxMHz := 0.0
		model := ""
		phys := map[string]bool{}
		coreCount := 0
		for _, line := range strings.Split(string(b), "\n") {
			parts := strings.SplitN(line, ":", 2)
			if len(parts) != 2 {
				continue
			}
			k := strings.TrimSpace(parts[0])
			v := strings.TrimSpace(parts[1])
			switch k {
			case "model name", "Hardware", "Processor":
				if model == "" && v != "" {
					model = v
				}
			case "cpu MHz":
				if f, err := strconv.ParseFloat(v, 64); err == nil && f > maxMHz {
					maxMHz = f
				}
			case "processor":
				coreCount++
			case "physical id", "core id":
				// 仅作去重辅助
			}
		}
		if model != "" {
			cpu["brand"] = model
		}
		cpu["total_cores"] = coreCount
		cpu["physical_cores"] = coreCount
		_ = phys
		cpu["freq_mhz"] = int(maxMHz)
	} else {
		degraded = append(degraded, "cpuinfo 读取失败")
	}

	mem := map[string]any{"total": uint64(0), "available": uint64(0), "percent": 0.0}
	if f, err := os.Open("/proc/meminfo"); err == nil {
		defer f.Close()
		vals := map[string]uint64{}
		sc := bufio.NewScanner(f)
		for sc.Scan() {
			fields := strings.Fields(sc.Text())
			if len(fields) >= 2 {
				if v, err := strconv.ParseUint(fields[1], 10, 64); err == nil {
					vals[strings.TrimSuffix(fields[0], ":")] = v * 1024
				}
			}
		}
		total := vals["MemTotal"]
		avail := vals["MemAvailable"]
		if avail == 0 {
			avail = vals["MemFree"] + vals["Buffers"] + vals["Cached"]
		}
		pct := 0.0
		if total > 0 {
			pct = float64(total-avail) / float64(total) * 100
		}
		mem = map[string]any{"total": total, "available": avail, "percent": round2(pct)}
	} else {
		degraded = append(degraded, "meminfo 读取失败")
	}

	disks := []map[string]any{}
	if b, err := os.ReadFile("/proc/mounts"); err == nil {
		seen := map[string]bool{}
		skipFS := map[string]bool{"proc": true, "sysfs": true, "devtmpfs": true, "devpts": true, "tmpfs": true, "cgroup": true, "cgroup2": true, "securityfs": true, "pstore": true, "debugfs": true, "tracefs": true, "mqueue": true, "hugetlbfs": true, "bpf": true, "autofs": true, "configfs": true, "fusectl": true, "overlay": true, "squashfs": true, "iso9660": true}
		for _, line := range strings.Split(string(b), "\n") {
			fields := strings.Fields(line)
			if len(fields) < 3 {
				continue
			}
			dev, mount, fstype := fields[0], fields[1], fields[2]
			if skipFS[fstype] || seen[mount] || !strings.HasPrefix(dev, "/dev/") {
				continue
			}
			seen[mount] = true
			var st syscall.Statfs_t
			if err := syscall.Statfs(mount, &st); err != nil {
				continue
			}
			total := st.Blocks * uint64(st.Bsize)
			free := st.Bavail * uint64(st.Bsize)
			pct := 0.0
			if total > 0 {
				pct = float64(total-free) / float64(total) * 100
			}
			disks = append(disks, map[string]any{
				"device": dev, "mountpoint": mount, "fstype": fstype,
				"total": total, "percent": round2(pct),
			})
		}
	} else {
		degraded = append(degraded, "mounts 读取失败")
	}

	info := getOSInfo()
	boot := ""
	if bt := bootTime(); !bt.IsZero() {
		boot = isoTime(bt)
	}
	res := map[string]any{
		"hostname":   info.Hostname,
		"os":         "Linux",
		"os_version": info.OsVersion,
		"os_release": info.Kernel,
		"os_pretty":  info.OsPrettyName,
		"boot_time":  boot,
		"cpu":        cpu,
		"memory":     mem,
		"disks":      disks,
		"timestamp":  isoTime(time.Now()),
	}
	if len(degraded) > 0 {
		res["degraded"] = degraded
	}
	return res, degraded
}

// ---------- 端口采集 ----------

type PortEntry struct {
	Protocol    string `json:"protocol"`
	LocalAddr   string `json:"localAddr"`
	RemoteAddr  string `json:"remoteAddr"`
	Status      string `json:"status"`
	PID         int    `json:"pid"`
	ProcessName string `json:"processName"`
}

func decodeProcAddr(hexAddr string, v6 bool) (string, int) {
	parts := strings.Split(hexAddr, ":")
	if len(parts) != 2 {
		return "", 0
	}
	port64, _ := strconv.ParseUint(parts[1], 16, 16)
	raw, err := hex.DecodeString(parts[0])
	if err != nil {
		return parts[0], int(port64)
	}
	if v6 && len(raw) == 16 {
		// /proc/net/tcp6 每 4 字节按主机序（小端）存放
		ip := make(net.IP, 16)
		for i := 0; i < 16; i += 4 {
			ip[i] = raw[i+3]
			ip[i+1] = raw[i+2]
			ip[i+2] = raw[i+1]
			ip[i+3] = raw[i]
		}
		return ip.String(), int(port64)
	}
	if len(raw) == 4 {
		return net.IPv4(raw[3], raw[2], raw[1], raw[0]).String(), int(port64)
	}
	return parts[0], int(port64)
}

func socketInodePIDMap() map[string]int {
	out := map[string]int{}
	entries, err := os.ReadDir("/proc")
	if err != nil {
		return out
	}
	for _, de := range entries {
		if !de.IsDir() {
			continue
		}
		pid, err := strconv.Atoi(de.Name())
		if err != nil || pid <= 0 {
			continue
		}
		fdDir := fmt.Sprintf("/proc/%d/fd", pid)
		fds, err := os.ReadDir(fdDir)
		if err != nil {
			continue
		}
		for _, fd := range fds {
			target, err := os.Readlink(filepath.Join(fdDir, fd.Name()))
			if err != nil || !strings.HasPrefix(target, "socket:[") {
				continue
			}
			inode := strings.TrimSuffix(strings.TrimPrefix(target, "socket:["), "]")
			if inode != "" {
				if _, exists := out[inode]; !exists {
					out[inode] = pid
				}
			}
		}
	}
	return out
}

func parseNetTable(path, proto string, v6 bool, inodePID map[string]int, procNames map[int]string) []PortEntry {
	f, err := os.Open(path)
	if err != nil {
		return nil
	}
	defer f.Close()
	out := []PortEntry{}
	sc := bufio.NewScanner(f)
	first := true
	for sc.Scan() {
		line := strings.TrimSpace(sc.Text())
		if first {
			first = false
			continue
		}
		fields := strings.Fields(line)
		if len(fields) < 10 {
			continue
		}
		stateHex := fields[3]
		status := ""
		switch strings.ToUpper(stateHex) {
		case "0A":
			status = "LISTEN"
		case "01":
			status = "ESTABLISHED"
		case "07":
			status = "LISTEN" // UDP socket bound
		}
		if status == "" {
			continue
		}
		if proto == "UDP" && status == "ESTABLISHED" {
			continue
		}
		lip, lport := decodeProcAddr(fields[1], v6)
		rip, rport := decodeProcAddr(fields[2], v6)
		local := fmt.Sprintf("%s:%d", lip, lport)
		remote := ""
		if rp := strings.TrimSpace(fields[2]); rp != "00000000:0000" && rp != "00000000000000000000000000000000:0000" && rport != 0 {
			remote = fmt.Sprintf("%s:%d", rip, rport)
		}
		inode := fields[9]
		pid := inodePID[inode]
		pname := ""
		if pid > 0 {
			pname = procNames[pid]
		}
		if pname == "" {
			if pid > 0 {
				pname = "unknown"
			} else {
				pname = "system"
			}
		}
		out = append(out, PortEntry{Protocol: proto, LocalAddr: local, RemoteAddr: remote, Status: status, PID: pid, ProcessName: pname})
	}
	return out
}

func CollectPorts() ([]PortEntry, error) {
	inodePID := socketInodePIDMap()
	procNames := map[int]string{}
	for _, pid := range inodePID {
		if _, ok := procNames[pid]; !ok {
			procNames[pid] = readFileTrim(fmt.Sprintf("/proc/%d/comm", pid))
		}
	}
	out := []PortEntry{}
	out = append(out, parseNetTable("/proc/net/tcp", "TCP", false, inodePID, procNames)...)
	out = append(out, parseNetTable("/proc/net/tcp6", "TCP", true, inodePID, procNames)...)
	out = append(out, parseNetTable("/proc/net/udp", "UDP", false, inodePID, procNames)...)
	out = append(out, parseNetTable("/proc/net/udp6", "UDP", true, inodePID, procNames)...)
	return out, nil
}

// ---------- 软件清单（dpkg / rpm 双路） ----------

type SoftwareEntry struct {
	Name        string `json:"name"`
	Version     string `json:"version"`
	InstallDate string `json:"installDate"`
	Publisher   string `json:"publisher"`
}

func CollectSoftware() ([]SoftwareEntry, []string) {
	out := []SoftwareEntry{}
	degraded := []string{}
	// 1) dpkg
	if text, err := execText(15*time.Second, "dpkg-query", "-W", "-f=${Package};${Version}\n"); err == nil {
		for _, line := range strings.Split(text, "\n") {
			parts := strings.SplitN(line, ";", 2)
			if len(parts) == 2 && parts[0] != "" {
				out = append(out, SoftwareEntry{Name: parts[0], Version: parts[1]})
			}
		}
	}
	// 2) rpm 兜底或主路（麒麟服务器/openEuler 常只有 rpm）
	if len(out) == 0 {
		if text, err := execText(20*time.Second, "rpm", "-qa", "--qf", "%{NAME};%{VERSION}-%{RELEASE}\n"); err == nil {
			for _, line := range strings.Split(text, "\n") {
				parts := strings.SplitN(line, ";", 2)
				if len(parts) == 2 && parts[0] != "" {
					out = append(out, SoftwareEntry{Name: parts[0], Version: parts[1]})
				}
			}
		} else {
			degraded = append(degraded, "软件清单为空（dpkg-query / rpm 均不可用）")
		}
	}
	return out, degraded
}

// ---------- USB 设备（sysfs + 本地历史） ----------

type USBEntry struct {
	Name         string `json:"name"`
	DeviceID     string `json:"deviceId"`
	SerialNumber string `json:"serialNumber"`
	LastSeen     string `json:"lastSeen"`
	Status       string `json:"status"`
	Class        string `json:"class"`
}

func readUSBHistory(path string) map[string]USBEntry {
	history := map[string]USBEntry{}
	b, err := os.ReadFile(path)
	if err != nil {
		return history
	}
	var list []USBEntry
	if jsonUnmarshal(b, &list) == nil {
		for _, it := range list {
			history[it.DeviceID] = it
		}
	}
	return history
}

func CollectUSB(historyPath string) ([]USBEntry, []string) {
	degraded := []string{}
	now := isoTime(time.Now())
	history := readUSBHistory(historyPath)
	connected := map[string]bool{}
	base := "/sys/bus/usb/devices"
	entries, err := os.ReadDir(base)
	if err == nil {
		for _, de := range entries {
			dir := filepath.Join(base, de.Name())
			vid := readFileTrim(filepath.Join(dir, "idVendor"))
			pid := readFileTrim(filepath.Join(dir, "idProduct"))
			if vid == "" && pid == "" {
				continue
			}
			name := readFileTrim(filepath.Join(dir, "product"))
			if name == "" {
				name = fmt.Sprintf("USB %s:%s", vid, pid)
			}
			serial := readFileTrim(filepath.Join(dir, "serial"))
			devID := fmt.Sprintf("usb:%s:%s", vid, pid)
			if serial != "" {
				devID += ":" + serial
			}
			item := USBEntry{Name: name, DeviceID: devID, SerialNumber: serial, LastSeen: now, Status: "CONNECTED", Class: "USB"}
			history[devID] = item
			connected[devID] = true
		}
	} else {
		degraded = append(degraded, "sysfs USB 不存在")
	}
	out := make([]USBEntry, 0, len(history))
	for id, item := range history {
		if !connected[id] {
			item.Status = "HISTORY"
		}
		out = append(out, item)
	}
	sort.Slice(out, func(i, j int) bool {
		if out[i].Status != out[j].Status {
			return out[i].Status == "CONNECTED"
		}
		return out[i].LastSeen > out[j].LastSeen
	})
	// 持久化历史，便于下次标出已拔出设备；失败不影响采集
	if b, err := jsonMarshal(out); err == nil {
		tmp := historyPath + ".tmp"
		if os.WriteFile(tmp, b, 0600) == nil {
			os.Rename(tmp, historyPath)
		}
	}
	return out, degraded
}

// ---------- 登录审计（wtmp 二进制解析 + 兜底 last） ----------

type LoginEntry struct {
	UserName  string `json:"userName"`
	Terminal  string `json:"terminal"`
	Host      string `json:"host"`
	LoginTime string `json:"loginTime"`
	Status    string `json:"status"`
}

func cString(b []byte) string {
	if idx := bytesIndexZero(b); idx >= 0 {
		b = b[:idx]
	}
	// utmp 文件字符串可能是 UTF-8 或本地编码，非法字节直接替换
	return strings.TrimSpace(strings.ToValidUTF8(string(b), ""))
}

func bytesIndexZero(b []byte) int {
	for i, v := range b {
		if v == 0 {
			return i
		}
	}
	return -1
}

func parseWtmp(path string) ([]LoginEntry, error) {
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	const recSize = 384
	out := []LoginEntry{}
	seen := map[string]bool{}
	buf := make([]byte, recSize)
	for {
		_, err := io.ReadFull(f, buf)
		if err != nil {
			break
		}
		utType := int16(binary.LittleEndian.Uint16(buf[0:2]))
		if utType != 7 { // USER_PROCESS
			continue
		}
		line := cString(buf[8:40])
		user := cString(buf[44:76])
		host := cString(buf[76:332])
		sec := int32(binary.LittleEndian.Uint32(buf[340:344]))
		if user == "" || sec <= 0 {
			continue
		}
		t := time.Unix(int64(sec), 0)
		if host == "" {
			host = "localhost"
		}
		key := user + "|" + strconv.FormatInt(int64(sec), 10)
		if seen[key] {
			continue
		}
		seen[key] = true
		out = append(out, LoginEntry{
			UserName: user, Terminal: line, Host: host,
			LoginTime: isoTime(t), Status: "HISTORICAL",
		})
	}
	// 只保留最近 50 条
	if len(out) > 50 {
		out = out[len(out)-50:]
	}
	return out, nil
}

func CollectLogins() ([]LoginEntry, []string) {
	degraded := []string{}
	entries, err := parseWtmp("/var/log/wtmp")
	if err != nil || len(entries) == 0 {
		// 某些精简系统没有 wtmp 权限/文件，尝试 last -F -w（超时保护）
		if text, e := execText(10*time.Second, "last", "-F", "-w", "-n", "30"); e == nil {
			seen := map[string]bool{}
			for _, line := range strings.Split(text, "\n") {
				fields := strings.Fields(line)
				if len(fields) < 3 || fields[0] == "wtmp" || strings.HasPrefix(line, "reboot") {
					continue
				}
				usr := fields[0]
				term := fields[1]
				host := "localhost"
				if len(fields) >= 4 && !strings.Contains(fields[2], ":") {
					host = fields[2]
				}
				key := usr + "|" + strings.Join(fields[len(fields)-1:], " ")
				if seen[key] {
					continue
				}
				seen[key] = true
				entries = append(entries, LoginEntry{
					UserName: usr, Terminal: term, Host: host,
					LoginTime: isoTime(time.Now()), Status: "HISTORICAL",
				})
				if len(entries) >= 30 {
					break
				}
			}
		}
	}
	if err != nil && len(entries) == 0 {
		degraded = append(degraded, "wtmp/last 均不可用")
	}
	return entries, degraded
}
