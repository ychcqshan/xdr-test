package main

import (
	"bufio"
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
)

// AgentVersion 探针版本。Linux 侧新增取证维度与命令审计降级能力，升次版本。
// 3.2.1：修复主网卡识别（旧实现只过滤 FlagUp/Loopback，未排除 APIPA 与虚拟网卡）。
// 3.2.2：修复 4xx 被当作成功（postWithRetry 对 4xx 曾 return nil，
//
//	导致终端登记信息被 403 拒后 userInfoSent 置 true、永久不再重试）；
//	同时修正心跳失败仍 markSuccess 的谎报。
//
// 3.2.3：日志轮转（原实现 O_APPEND 无上限，断网重试时无限增长）；
//
//	默认 10MB × 5，可用 config.yaml 的 logging.max_bytes / backup_count 调整。
//
// 3.2.4：进程链检测（(父,子) 二元组 6 条规则，只检测不告警，走 DETECT 事件）；
//
//	进程上报补 ppid + memoryPercent（ppid 一直在采、一直没报，导致服务端
//	还原不出进程树）；/proc 轮询拆成采集一次喂两条链路，且不再只在无 auditd 时启动。
const AgentVersion = "3.2.4"

// Config 是 Go 探针的配置，字段与 Python 探针的 config.yaml 保持同名同义，
// 便于运维沿用同一份配置模板。解析器只实现标量与两级缩进（无列表），
// 足够覆盖安装模板，避免为一个配置文件引入外部 YAML 依赖。
type Config struct {
	Path      string
	BaseDir   string
	ServerURL string
	AgentID   string
	// 注册凭证：与服务端 XDR_ENROLL_SECRET 一致，缺失时注册会被拒绝（HTTP 401）
	EnrollSecret string
	// 是否校验服务端证书，默认 true；仅自签过渡环境可临时关闭
	VerifyTLS bool
	// 自定义 CA 证书路径，相对路径按程序目录解析
	CABundle           string
	CommandInterval    int
	AssetInterval      int
	ExtraInterval      int
	ForensicInterval   int
	HeartbeatInterval  int
	FlushInterval      int
	PolicyInterval     int
	ComplianceInterval int
	UpgradeEnabled     bool
	UpgradeInterval    int
	Timeout            int
	RetryTimes         int
	RetryDelay         int
	CacheDays          int
	CacheMaxMB         int
	CacheMaxRows       int
	Compress           bool
	AgentBind          string
	UnitLevel1         string
	UnitLevel2         string
	UnitLevel3         string
	UnitLevel4         string
	Department         string
	Username           string
	Post               string
	Phone              string
	Email              string
	// 日志轮转：单文件上限与备份个数。默认 10MB × 5，与 Windows 版
	// Python 探针的 RotatingFileHandler 保持一致。
	LogMaxBytes    int
	LogBackupCount int
	// 进程链检测（只检测不告警）。默认开启：
	// 它是 Linux 上唯一能看出"谁起了谁"的能力，关掉等于放弃主场景。
	// 误报靠三层白名单压，而不是靠关功能。
	DetectChainEnabled bool
	// 端口扫描检测（只检测不告警，走 DETECT 事件）。
	// 默认关闭：阈值必须用真实流量分布校准后再开，
	// 拍脑袋开阈值只会让人对检测能力失去信任。
	ScanDetectEnabled  bool
	ScanMinDistinctIPs int
	ScanMaxAvgPackets  int
	ScanMaxPorts       int
	ScanSampleSize     int
	// 豁免端口用逗号分隔的字符串表达。
	// 配置文件解析器只支持标量与两级缩进，不支持 YAML 列表，
	// 所以这里刻意用 "53,123,161,1900" 这种形式而不是 [53, 123]。
	ScanExemptPorts string
}

func defaultConfig(base string) Config {
	return Config{
		BaseDir:            base,
		Path:               filepath.Join(base, "config.yaml"),
		CommandInterval:    10,
		AssetInterval:      60,
		ExtraInterval:      600,
		ForensicInterval:   3600,
		HeartbeatInterval:  300,
		FlushInterval:      60,
		PolicyInterval:     600,
		ComplianceInterval: 21600,
		UpgradeEnabled:     true,
		UpgradeInterval:    60,
		Timeout:            15,
		RetryTimes:         3,
		RetryDelay:         5,
		CacheDays:          7,
		CacheMaxMB:         50,
		CacheMaxRows:       200000,
		Compress:           true,
		VerifyTLS:          true,
		LogMaxBytes:        defaultLogMaxBytes,
		LogBackupCount:     defaultLogBackupCount,
		DetectChainEnabled: true,
		ScanDetectEnabled:  false,
		ScanMinDistinctIPs: 50,
		ScanMaxAvgPackets:  10,
		ScanMaxPorts:       3,
		ScanSampleSize:     20,
		ScanExemptPorts:    "53,123,161,1900",
	}
}

func baseDir() string {
	if exe, err := os.Executable(); err == nil {
		dir := filepath.Dir(exe)
		// 开发态 go run / go test 时二进制在临时目录，优先读工作目录里的配置
		if _, err := os.Stat(filepath.Join(dir, "config.yaml")); err == nil {
			return dir
		}
		if cwd, err := os.Getwd(); err == nil {
			if _, err := os.Stat(filepath.Join(cwd, "config.yaml")); err == nil {
				return cwd
			}
		}
		return dir
	}
	cwd, _ := os.Getwd()
	return cwd
}

func loadConfig(path string) (Config, error) {
	base := baseDir()
	if path == "" {
		path = filepath.Join(base, "config.yaml")
	} else if abs, err := filepath.Abs(path); err == nil {
		path = abs
		base = filepath.Dir(abs)
	}
	cfg := defaultConfig(base)
	cfg.Path = path
	f, err := os.Open(path)
	if err != nil {
		return cfg, err
	}
	defer f.Close()

	section := ""
	values := map[string]string{}
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 0, 64*1024), 1024*1024)
	for sc.Scan() {
		raw := strings.TrimRight(sc.Text(), "\r")
		trimmed := strings.TrimSpace(raw)
		if trimmed == "" || strings.HasPrefix(trimmed, "#") {
			continue
		}
		indent := len(raw) - len(strings.TrimLeft(raw, " "))
		if indent == 0 {
			if strings.HasSuffix(trimmed, ":") {
				section = strings.TrimSuffix(trimmed, ":")
				continue
			}
			section = ""
		}
		if !strings.Contains(trimmed, ":") {
			continue
		}
		parts := strings.SplitN(trimmed, ":", 2)
		key := strings.TrimSpace(parts[0])
		val := strings.TrimSpace(parts[1])
		val = strings.Trim(val, `"'`)
		// 去掉行尾注释（简单处理，不处理引号内 #）
		if idx := strings.Index(val, " #"); idx >= 0 && !strings.Contains(val[:idx], `"`) {
			val = strings.TrimSpace(val[:idx])
		}
		full := key
		if indent > 0 && section != "" {
			full = section + "." + key
		}
		values[full] = val
	}
	if err := sc.Err(); err != nil {
		return cfg, err
	}

	get := func(key string) string { return values[key] }
	getInt := func(key string, def int) int {
		if v, ok := values[key]; ok && v != "" {
			if n, err := strconv.Atoi(v); err == nil {
				return n
			}
		}
		return def
	}
	getBool := func(key string, def bool) bool {
		if v, ok := values[key]; ok && v != "" {
			return strings.EqualFold(v, "true") || v == "1" || strings.EqualFold(v, "yes")
		}
		return def
	}

	cfg.ServerURL = get("agent.server_url")
	cfg.AgentID = get("agent.agent_id")
	// 环境变量优先：批量部署时由安装脚本注入，避免密钥随配置包在多台机器间复制
	if v := strings.TrimSpace(os.Getenv("XDR_ENROLL_SECRET")); v != "" {
		cfg.EnrollSecret = v
	} else {
		cfg.EnrollSecret = get("agent.enroll_secret")
	}
	cfg.VerifyTLS = getBool("agent.verify_tls", cfg.VerifyTLS)
	if v := strings.TrimSpace(os.Getenv("XDR_VERIFY_TLS")); v != "" {
		cfg.VerifyTLS = !(strings.EqualFold(v, "0") || strings.EqualFold(v, "false") ||
			strings.EqualFold(v, "no") || strings.EqualFold(v, "off"))
	}
	cfg.CABundle = get("agent.ca_bundle")
	if v := strings.TrimSpace(os.Getenv("XDR_CA_BUNDLE")); v != "" {
		cfg.CABundle = v
	}
	if cfg.CABundle != "" && !filepath.IsAbs(cfg.CABundle) {
		// 相对路径按程序目录解析：计划任务启动时工作目录是 / 或 C:\Windows\System32，
		// 用工作目录会导致"手工跑能通、装成服务就不通"。
		cfg.CABundle = filepath.Join(base, cfg.CABundle)
	}
	cfg.CommandInterval = getInt("agent.command_interval", cfg.CommandInterval)
	cfg.AssetInterval = getInt("collector.asset_interval", cfg.AssetInterval)
	cfg.ExtraInterval = getInt("collector.extra_interval", cfg.ExtraInterval)
	cfg.ForensicInterval = getInt("collector.forensic_interval", cfg.ForensicInterval)
	cfg.HeartbeatInterval = getInt("heartbeat.interval", cfg.HeartbeatInterval)
	cfg.FlushInterval = getInt("comm.flush_interval", cfg.FlushInterval)
	cfg.Timeout = getInt("comm.timeout", cfg.Timeout)
	cfg.RetryTimes = getInt("comm.retry_times", cfg.RetryTimes)
	cfg.RetryDelay = getInt("comm.retry_delay", cfg.RetryDelay)
	cfg.CacheDays = getInt("comm.cache_days", cfg.CacheDays)
	cfg.CacheMaxMB = getInt("comm.cache_max_mb", cfg.CacheMaxMB)
	cfg.CacheMaxRows = getInt("comm.cache_max_rows", cfg.CacheMaxRows)
	cfg.Compress = getBool("comm.compress", true)
	cfg.PolicyInterval = getInt("policy.sync_interval", cfg.PolicyInterval)
	cfg.ComplianceInterval = getInt("compliance.interval", cfg.ComplianceInterval)
	cfg.UpgradeEnabled = getBool("upgrade.enabled", true)
	cfg.UpgradeInterval = getInt("upgrade.interval", cfg.UpgradeInterval)
	if cfg.UpgradeInterval < 30 {
		cfg.UpgradeInterval = 30
	}
	// 日志轮转：与 Python 探针的 logging.max_bytes / logging.backup_count 同名，
	// 便于两端共用一份配置模板。
	cfg.LogMaxBytes = getInt("logging.max_bytes", cfg.LogMaxBytes)
	cfg.LogBackupCount = getInt("logging.backup_count", cfg.LogBackupCount)
	if cfg.LogBackupCount < 0 {
		cfg.LogBackupCount = 0
	}
	// 进程链检测：只检测不告警，默认开启。
	cfg.DetectChainEnabled = getBool("detect.chain_enabled", cfg.DetectChainEnabled)

	// 端口扫描检测：只检测不告警，默认关闭（阈值待实盘校准）。
	cfg.ScanDetectEnabled = getBool("detect.scan_enabled", cfg.ScanDetectEnabled)
	cfg.ScanMinDistinctIPs = getInt("detect.scan_min_distinct_ips", cfg.ScanMinDistinctIPs)
	cfg.ScanMaxAvgPackets = getInt("detect.scan_max_avg_packets", cfg.ScanMaxAvgPackets)
	cfg.ScanMaxPorts = getInt("detect.scan_max_ports", cfg.ScanMaxPorts)
	cfg.ScanSampleSize = getInt("detect.scan_sample_size", cfg.ScanSampleSize)
	cfg.ScanExemptPorts = get("detect.scan_exempt_ports")
	// 阈值下限保护：0 会让"不同 IP 数 >= 0"恒成立，等于每轮都报，
	// 那不是"敏感"而是"坏了"。宁可拒绝非法值回退默认。
	if cfg.ScanMinDistinctIPs < 2 {
		cfg.ScanMinDistinctIPs = 50
	}
	if cfg.ScanMaxAvgPackets < 1 {
		cfg.ScanMaxAvgPackets = 10
	}
	if cfg.ScanMaxPorts < 1 {
		cfg.ScanMaxPorts = 3
	}
	if cfg.ScanSampleSize < 1 {
		cfg.ScanSampleSize = 20
	}
	if cfg.ScanSampleSize > 200 {
		cfg.ScanSampleSize = 200
	}

	cfg.AgentBind = get("user_info.unit_level1")
	cfg.UnitLevel1 = get("user_info.unit_level1")
	cfg.UnitLevel2 = get("user_info.unit_level2")
	cfg.UnitLevel3 = get("user_info.unit_level3")
	cfg.UnitLevel4 = get("user_info.unit_level4")
	cfg.Department = get("user_info.department")
	cfg.Username = get("user_info.username")
	cfg.Post = get("user_info.post")
	cfg.Phone = get("user_info.phone")
	cfg.Email = get("user_info.email")

	if strings.TrimSpace(cfg.ServerURL) == "" {
		return cfg, fmt.Errorf("config.yaml 缺少 agent.server_url")
	}
	if !strings.HasPrefix(cfg.ServerURL, "http://") && !strings.HasPrefix(cfg.ServerURL, "https://") {
		return cfg, fmt.Errorf("agent.server_url 必须以 http:// 或 https:// 开头")
	}
	cfg.ServerURL = strings.TrimRight(cfg.ServerURL, "/")
	if cfg.AssetInterval < 10 {
		cfg.AssetInterval = 10
	}
	if cfg.CommandInterval < 5 {
		cfg.CommandInterval = 5
	}
	if cfg.ExtraInterval < 60 {
		cfg.ExtraInterval = 60
	}
	if cfg.Timeout < 1 {
		cfg.Timeout = 15
	}
	return cfg, nil
}

func tokenPath(cfg Config) string {
	return filepath.Join(cfg.BaseDir, ".agent_token")
}

// scanThresholdsFrom 把配置转成检测器用的阈值结构。
//
// 单独抽出来是为了让"配置解析"和"检测逻辑"解耦：
// 检测器不认 yaml 也不认 Config，只认阈值，测试时可以随手构造。
func scanThresholdsFrom(cfg Config) scanThresholds {
	th := defaultScanThresholds()
	th.Enabled = cfg.ScanDetectEnabled
	th.MinDistinctIPs = cfg.ScanMinDistinctIPs
	th.MaxAvgPackets = cfg.ScanMaxAvgPackets
	th.MaxPorts = cfg.ScanMaxPorts
	th.SampleSize = cfg.ScanSampleSize
	// 用逗号分隔而不是 YAML 列表，原因见 Config.ScanExemptPorts 的注释。
	// 解析时逐项 Atoi，非法项静默跳过：一个写错的端口号不该让整个检测停摆。
	if strings.TrimSpace(cfg.ScanExemptPorts) != "" {
		exempt := map[uint16]struct{}{}
		for _, part := range strings.Split(cfg.ScanExemptPorts, ",") {
			part = strings.TrimSpace(part)
			if part == "" {
				continue
			}
			n, err := strconv.Atoi(part)
			if err != nil || n < 0 || n > 65535 {
				continue
			}
			exempt[uint16(n)] = struct{}{}
		}
		// 解析结果为空说明配置项全是垃圾值，此时保留默认豁免表，
		// 而不是"没有豁免"——后者会让 DNS/NTP 立刻触发误报。
		if len(exempt) > 0 {
			th.ExemptPorts = exempt
		}
	}
	return th
}

func readToken(cfg Config) string {
	b, err := os.ReadFile(tokenPath(cfg))
	if err != nil {
		return ""
	}
	return strings.TrimSpace(string(b))
}

func writeToken(cfg Config, token string) error {
	return os.WriteFile(tokenPath(cfg), []byte(token), 0600)
}

// saveAgentID 只改 agent 段内的 agent_id 行，保留用户注释与字段顺序。
func saveAgentID(cfg *Config, agentID string) error {
	b, err := os.ReadFile(cfg.Path)
	if err != nil {
		return err
	}
	lines := strings.Split(string(b), "\n")
	inAgent := false
	replaced := false
	agentLine := -1
	for i, raw := range lines {
		trimmed := strings.TrimSpace(raw)
		indent := len(raw) - len(strings.TrimLeft(raw, " "))
		if trimmed == "" || strings.HasPrefix(trimmed, "#") {
			continue
		}
		if indent == 0 {
			inAgent = strings.HasPrefix(trimmed, "agent:")
			if inAgent {
				agentLine = i
			}
			continue
		}
		if inAgent && strings.HasPrefix(trimmed, "agent_id:") {
			lines[i] = fmt.Sprintf("  agent_id: %s", agentID)
			replaced = true
			break
		}
	}
	if !replaced {
		if agentLine >= 0 {
			lines = append(lines[:agentLine+1], append([]string{"  agent_id: " + agentID}, lines[agentLine+1:]...)...)
		} else {
			lines = append([]string{"agent:", "  agent_id: " + agentID}, lines...)
		}
	}
	content := strings.Join(lines, "\n")
	if err := os.WriteFile(cfg.Path, []byte(content), 0600); err != nil {
		return err
	}
	cfg.AgentID = agentID
	return nil
}
