package main

// 端口扫描检测（只检测不告警，走 DETECT 事件）。
//
// 为什么需要它：服务器被大规模扫描时，探针会把"每个被扫 IP 的每个端口"都
// 当成一条独立流量入库。线上实测单台机器 90% 的 TRAFFIC 行来自此类流量
// （716,146 条里 699,442 条指向 22 端口，涉及 40 万个不同目的 IP），
// 一天 28 万行，把真正有价值的业务外联全部淹掉。
//
// 判定分两个方向，方向决定看哪个字段：
//
//	出站扫描（本机在扫别人）：dstIp 是外部，看 dstIp 的离散度。
//	   本机连 40 万个不同 IP 的 22 端口 —— 这是扫描源。
//	入站扫描（别人在扫本机）：dstIp 是本机，源端口随每次连接变化，
//	   所以同一条扫描会表现为大量"不同 srcIp → 本机某端口"。
//	   此时看 srcIp 的离散度，不能看 dstIp（dstIp 恒为本机，永远只有一个值，
//	   按 dstIp 聚合会把整场扫描压成一条，等于没检测到）。
//
// 这条方向区分是扫描检测能否成立的前提：只按 dstIp 聚合，入站扫描会
// 因为 dstIp 全等于本机而聚合度爆表，反而被判定为"不是扫描"。

import (
	"fmt"
	"net"
	"sort"
	"sync"
	"time"
)

// 扫描方向常量。上报时原样带给服务端，用于展示与区分规则。
const (
	scanOutbound = "OUTBOUND" // 本机 → 外部，本机是扫描源
	scanInbound  = "INBOUND"  // 外部 → 本机，本机是扫描目标
)

// scanGroupKey 是一轮的聚合键。
//
// 出站与入站分开聚合，因为两边"被扫描的端口"含义不同：
//   - 出站：dport 是对方端口（本机在探对方哪个端口）
//   - 入站：dport 是本机端口（对方在探本机哪个端口）
//
// 两种情况下 dport 都是"目标端口的稳定标识"，所以都放进键里。
type scanGroupKey struct {
	direction string
	otherIP   string // 出站=本机IP；入站=本机IP
	port      uint16
	proto     uint8
}

// scanAgg 是一组的累计状态。
type scanAgg struct {
	// peers 是"对端 IP"集合：
	//   出站扫描 → 目的 IP（本机在打谁）
	//   入站扫描 → 源 IP（谁在打本机）
	peers map[string]struct{}
	// packets 与 sessions 用于算"平均每个对端打了多少"。
	// 扫描的典型特征是探一下就走，平均报文数很低；
	// 正常业务（哪怕对端很多，如 CDN 下载）每个对端的报文数会高得多。
	packets  int
	sessions int
	// firstAt/lastAt 记录本轮窗口的实际跨度，上报时给研判人看。
	firstAt time.Time
	lastAt  time.Time
}

// scanDetector 在采集周期内累积流量特征，周期结束时判定是否构成扫描。
//
// 与 TrafficCollector 的关系：它不自己抓包，只吃 Collect() 吐出来的行。
// 这样扫描判定与流量采集共用同一次抓包结果，不额外消耗 CPU，
// 也避免了两套抓包逻辑对同一份流量给出不同结论。
type scanDetector struct {
	mu     sync.Mutex
	groups map[scanGroupKey]*scanAgg
	// localIPs 是本机全部 IPv4 地址，用于判定方向。
	// 每次构造时快照一次即可：采集周期只有几分钟，
	// 期间 DHCP 换 IP 的极端情况会让方向判错一轮，可接受。
	localIPs map[string]struct{}
	window   time.Time
}

func newScanDetector(localIPs []string) *scanDetector {
	set := make(map[string]struct{}, len(localIPs))
	for _, ip := range localIPs {
		if ip != "" {
			set[ip] = struct{}{}
		}
	}
	return &scanDetector{
		groups:   map[scanGroupKey]*scanAgg{},
		localIPs: set,
		window:   time.Now(),
	}
}

// Observe 把一轮采集到的流量行喂给检测器。
//
// 行格式与 TrafficCollector.Collect() 的输出一致：
// srcIp / dstIp / dstPort / protocol / count / sessions。
// 任何一行字段缺失都直接跳过，不 panic——检测器不能因为一条脏数据
// 把整轮流量上报带崩。
func (d *scanDetector) Observe(rows []map[string]any) {
	if d == nil || len(rows) == 0 {
		return
	}
	d.mu.Lock()
	defer d.mu.Unlock()

	for _, r := range rows {
		src, _ := r["srcIp"].(string)
		dst, _ := r["dstIp"].(string)
		if src == "" || dst == "" {
			continue
		}
		port := uint16(asIntAny(r["dstPort"]))
		proto := uint8(asIntAny(r["protocol"]))
		packets := asIntAny(r["count"])
		sessions := asIntAny(r["sessions"])
		if sessions <= 0 {
			sessions = 1
		}

		_, srcLocal := d.localIPs[src]
		_, dstLocal := d.localIPs[dst]

		// 本机到本机的流量（含容器网桥、回环）不参与判定：
		// 本地服务互调会产生大量"不同端口"，但它不是扫描，也不是外联。
		if srcLocal && dstLocal {
			continue
		}

		var key scanGroupKey
		var peer string
		switch {
		case srcLocal && !dstLocal:
			// 出站：本机是发起方，对端是目的 IP
			key = scanGroupKey{direction: scanOutbound, otherIP: src, port: port, proto: proto}
			peer = dst
		case !srcLocal && dstLocal:
			// 入站：对端是发起方，本机是被扫目标
			key = scanGroupKey{direction: scanInbound, otherIP: dst, port: port, proto: proto}
			peer = src
		default:
			// 两端都不是本机（混杂模式下的旁路流量），不做扫描判定。
			// 这类流量不代表以本机为主体的行为，误判成本高于漏判。
			continue
		}

		agg := d.groups[key]
		if agg == nil {
			agg = &scanAgg{peers: map[string]struct{}{}, firstAt: d.window}
			d.groups[key] = agg
		}
		agg.peers[peer] = struct{}{}
		agg.packets += packets
		agg.sessions += sessions
		agg.lastAt = time.Now()
	}
}

// scanThresholds 是一轮判定用的阈值，全部来自 config.yaml。
type scanThresholds struct {
	Enabled bool
	// MinDistinctIPs：同组内不同对端 IP 数达到多少才算扫描。
	// 正常业务一分钟内连几十个不同 IP 的同一端口是可能的（CDN），
	// 所以这一条单独不足以定论，必须配合下面的平均值条件。
	MinDistinctIPs int
	// MaxAvgPackets：平均每个对端的报文数上限。
	// 扫描是"探一下就换下一个"，平均值很低；
	// CDN 下载虽然对端多，但每个对端都有大量报文，平均值会高。
	// 这一条是防误报的关键，不能省。
	MaxAvgPackets int
	// MaxPorts：一轮内命中的端口种类上限。
	// 超过说明是多端口扫描，属于另一个检测场景，先不在这里合并处理。
	MaxPorts int
	// SampleSize：上报时附带的对端 IP 样本数，避免一条事件塞 40 万个 IP。
	SampleSize int
	// ExemptPorts：天然高频多点的端口，直接豁免。
	// 53 DNS、123 NTP、161 SNMP、1900 SSDP 都会 multicast 或被大量源访问，
	// 不豁免必然误报。
	ExemptPorts map[uint16]struct{}
}

// defaultScanThresholds 返回一组保守默认值。
// 默认 Enabled=false：先只统计不拦截，用真实分布校准后再打开。
func defaultScanThresholds() scanThresholds {
	return scanThresholds{
		Enabled:        false,
		MinDistinctIPs: 50,
		MaxAvgPackets:  10,
		MaxPorts:       3,
		SampleSize:     20,
		ExemptPorts:    map[uint16]struct{}{53: {}, 123: {}, 161: {}, 1900: {}},
	}
}

// Take 结束当前窗口，返回判定为扫描的发现，并重置累积状态。
//
// 无论是否命中，窗口都会被重置——这是"每轮独立判定"，
// 不做跨轮累积。跨轮累积会让慢速扫描在若干轮后攒够 IP 数突然报出来，
// 那时早已停止，研判价值反而降低。慢速扫描是已知盲区，明确不做。
func (d *scanDetector) Take(th scanThresholds) []detection {
	if d == nil {
		return nil
	}
	d.mu.Lock()
	defer d.mu.Unlock()

	totalPorts := len(d.groups)
	found := make([]detection, 0, 4)
	for key, agg := range d.groups {
		distinct := len(agg.peers)
		if distinct < th.MinDistinctIPs {
			continue
		}
		if _, exempt := th.ExemptPorts[key.port]; exempt {
			continue
		}
		// 平均报文数：用 packets/peers，而不是 packets/sessions。
		// sessions 在入站方向会因为源端口随机而虚高，用它做分母会把
		// "打了 4 个包的一条连接"算成"每会话 4 个包"，数值接近但含义不同；
		// 用 peers 做分母表达的是"每个对端被打了多少"，两个方向都成立。
		avg := 0
		if distinct > 0 {
			avg = agg.packets / distinct
		}
		if avg > th.MaxAvgPackets {
			continue
		}
		// 多端口扫描：本轮命中的端口种类过多时，单端口规则会各自报一条，
		// 反而把一次扫描拆成十几条噪音。交给 MaxPorts 控制。
		if totalPorts > th.MaxPorts {
			continue
		}

		sample := make([]string, 0, th.SampleSize)
		for ip := range agg.peers {
			if len(sample) >= th.SampleSize {
				break
			}
			sample = append(sample, ip)
		}
		// map 遍历顺序随机，排序只为让同一批数据每次上报结果稳定，便于对拍
		sort.Strings(sample)

		direction := key.direction
		ruleID := "NET_SCAN_OUTBOUND_SINGLE_PORT"
		mitre := "T1046"
		summary := ""
		if direction == scanOutbound {
			summary = fmt.Sprintf("%s 在采集周期内向 %d 个不同 IP 的 %d/%s 端口发起连接（平均每 IP %d 个报文），疑似端口扫描",
				key.otherIP, distinct, key.port, protoName(key.proto), avg)
		} else {
			ruleID = "NET_SCAN_INBOUND_SINGLE_PORT"
			summary = fmt.Sprintf("本机 %s 的 %d/%s 端口在采集周期内被 %d 个不同 IP 访问（平均每 IP %d 个报文），疑似被端口扫描",
				key.otherIP, key.port, protoName(key.proto), distinct, avg)
		}

		found = append(found, detection{
			Type:     "PORT_SCAN",
			Severity: "MEDIUM",
			RuleID:   ruleID,
			RuleName: "端口扫描（" + direction + "）",
			Mitre:    mitre,
			Summary:  summary,
			// 扫描没有 pid 概念，保持 0。服务端去重键里有 pid，
			// 所以额外靠 windowStart 区分不同窗口（见上报 extra）。
			PID: 0,
			Extra: map[string]any{
				"direction":         direction,
				"localIp":           key.otherIP,
				"dstPort":           key.port,
				"protocol":          key.proto,
				"distinctPeers":     distinct,
				"totalPackets":      agg.packets,
				"totalSessions":     agg.sessions,
				"avgPacketsPerPeer": avg,
				"windowStart":       agg.firstAt.Format(time.RFC3339),
				"windowSeconds":     int(agg.lastAt.Sub(agg.firstAt).Seconds()),
				"samplePeers":       sample,
			},
			At: time.Now().Format(time.RFC3339),
		})
	}

	d.groups = map[scanGroupKey]*scanAgg{}
	d.window = time.Now()
	return found
}

// Reset 清空累积状态，用于关闭检测时避免残留垃圾。
func (d *scanDetector) Reset() {
	if d == nil {
		return
	}
	d.mu.Lock()
	d.groups = map[scanGroupKey]*scanAgg{}
	d.window = time.Now()
	d.mu.Unlock()
}

// asIntAny 把 JSON 解出来的任意数值转成 int。
// 服务端存的是 JSON，数值可能落成 float64；本地聚合的是 int。
// 两种都要吃，不能假设类型。
func asIntAny(v any) int {
	switch n := v.(type) {
	case int:
		return n
	case int32:
		return int(n)
	case int64:
		return int(n)
	case float64:
		return int(n)
	case float32:
		return int(n)
	case uint16:
		return int(n)
	case uint8:
		return int(n)
	default:
		return 0
	}
}

// protoName 把协议号转成可读名，用于 summary 文案。
func protoName(p uint8) string {
	switch p {
	case 6:
		return "TCP"
	case 17:
		return "UDP"
	case 1:
		return "ICMP"
	default:
		return fmt.Sprintf("%d", p)
	}
}

// localIPv4s 返回本机全部 IPv4 地址（不含回环），用于扫描方向判定。
//
// 不能用主网卡那一个地址：容器网桥（172.17.0.1）、KVM 网桥、bond 从属
// 都会让同一个进程看到多个"本机地址"，只认一个会让另一部分流量
// 被判成"两端都不是本机"而被静默丢弃。
//
// 这里直接用 net.InterfaceAddrs 而不是平台采集那套：
// 那边为"上报终端主 IP"做了多层启发式（路由出口法、APIPA 排除等），
// 目标是选出唯一的对外地址；而这里要的是**全集**，两者目的相反，
// 复用它反而会漏掉网桥地址。
func localIPv4s() []string {
	addrs, err := net.InterfaceAddrs()
	if err != nil {
		return nil
	}
	seen := map[string]struct{}{}
	out := make([]string, 0, len(addrs))
	for _, addr := range addrs {
		var ip net.IP
		switch a := addr.(type) {
		case *net.IPNet:
			ip = a.IP
		case *net.IPAddr:
			ip = a.IP
		}
		v4 := ip.To4()
		if v4 == nil || v4.IsLoopback() {
			continue
		}
		s := v4.String()
		if _, ok := seen[s]; ok {
			continue
		}
		seen[s] = struct{}{}
		out = append(out, s)
	}
	return out
}
