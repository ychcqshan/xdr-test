package main

// 端口扫描检测的单元测试。
//
// 重点覆盖"方向判定"——这是整个检测能否成立的前提：
//   出站扫描看 dstIp 离散度（本机在扫别人）
//   入站扫描看 srcIp 离散度（别人在扫本机）
// 只按 dstIp 聚合的话，入站扫描的 dstIp 恒等于本机，
// 会被聚合度极高的假象骗过去，判定为"不是扫描"。

import (
	"strconv"
	"strings"
	"testing"
)

func newTestDetector(localIPs ...string) *scanDetector {
	return newScanDetector(localIPs)
}

// row 构造一行流量，字段与 TrafficCollector.Collect() 输出一致。
func row(src, dst string, dport int, packets, sessions int) map[string]any {
	return map[string]any{
		"srcIp":    src,
		"dstIp":    dst,
		"dstPort":  dport,
		"protocol": 6,
		"count":    packets,
		"sessions": sessions,
	}
}

func TestScanDetectOutbound(t *testing.T) {
	d := newTestDetector("192.168.1.10")
	// 本机向 60 个不同 IP 的 22 端口各发 4 个包：典型扫描
	for i := 0; i < 60; i++ {
		d.Observe([]map[string]any{row("192.168.1.10", "203.0.113."+strconv.Itoa(i), 22, 4, 1)})
	}
	th := defaultScanThresholds()
	th.Enabled = true
	found := d.Take(th)
	if len(found) != 1 {
		t.Fatalf("应检出 1 条出站扫描，实际 %d 条", len(found))
	}
	got := found[0]
	if got.RuleID != "NET_SCAN_OUTBOUND_SINGLE_PORT" {
		t.Errorf("规则ID 应为出站规则，实际 %s", got.RuleID)
	}
	if found[0].Extra["direction"] != scanOutbound {
		t.Errorf("方向应为 OUTBOUND，实际 %v", found[0].Extra["direction"])
	}
	if found[0].Extra["distinctPeers"] != 60 {
		t.Errorf("对端数应为 60，实际 %v", found[0].Extra["distinctPeers"])
	}
}

func TestScanDetectInbound(t *testing.T) {
	d := newTestDetector("192.168.1.10")
	// 60 个不同外部 IP 打本机 22 端口：典型被扫描
	// 注意 dstIp 恒为本机，若只按 dstIp 聚合会只剩 1 个"对端"，检不出来
	for i := 0; i < 60; i++ {
		d.Observe([]map[string]any{row("203.0.113."+strconv.Itoa(i), "192.168.1.10", 22, 4, 1)})
	}
	th := defaultScanThresholds()
	th.Enabled = true
	found := d.Take(th)
	if len(found) != 1 {
		t.Fatalf("应检出 1 条入站扫描，实际 %d 条", len(found))
	}
	if found[0].RuleID != "NET_SCAN_INBOUND_SINGLE_PORT" {
		t.Errorf("规则ID 应为入站规则，实际 %s", found[0].RuleID)
	}
	if found[0].Extra["direction"] != scanInbound {
		t.Errorf("方向应为 INBOUND，实际 %v", found[0].Extra["direction"])
	}
	// 入站时 localIp 应该是本机地址，不是对端
	if found[0].Extra["localIp"] != "192.168.1.10" {
		t.Errorf("localIp 应为本机地址，实际 %v", found[0].Extra["localIp"])
	}
}

func TestScanDetectBelowThreshold(t *testing.T) {
	d := newTestDetector("192.168.1.10")
	// 只有 10 个对端，未达 50 的门槛
	for i := 0; i < 10; i++ {
		d.Observe([]map[string]any{row("192.168.1.10", "203.0.113."+strconv.Itoa(i), 22, 4, 1)})
	}
	th := defaultScanThresholds()
	th.Enabled = true
	if found := d.Take(th); len(found) != 0 {
		t.Fatalf("未达阈值不应检出，实际 %d 条", len(found))
	}
}

func TestScanDetectHighAvgPacketsNotScan(t *testing.T) {
	d := newTestDetector("192.168.1.10")
	// 60 个对端，但每个对端 500 个包：这是 CDN 下载，不是扫描
	// 这一条是防误报的关键，必须能挡住
	for i := 0; i < 60; i++ {
		d.Observe([]map[string]any{row("192.168.1.10", "203.0.113."+strconv.Itoa(i), 443, 500, 10)})
	}
	th := defaultScanThresholds()
	th.Enabled = true
	if found := d.Take(th); len(found) != 0 {
		t.Fatalf("高报文数不应判为扫描（CDN 场景），实际 %d 条", len(found))
	}
}

func TestScanDetectExemptPort(t *testing.T) {
	d := newTestDetector("192.168.1.10")
	// DNS 被大量源访问是正常的，豁免后不报
	for i := 0; i < 60; i++ {
		r := row("8.8.8.8", "192.168.1.10", 53, 2, 1)
		r["protocol"] = 17
		d.Observe([]map[string]any{r})
	}
	th := defaultScanThresholds()
	th.Enabled = true
	if found := d.Take(th); len(found) != 0 {
		t.Fatalf("豁免端口不应检出，实际 %d 条", len(found))
	}
}

func TestScanDetectSkipsLocalToLocal(t *testing.T) {
	d := newTestDetector("192.168.1.10", "172.17.0.1")
	// 本机到本机（含容器网桥互调）不参与判定
	for i := 0; i < 60; i++ {
		d.Observe([]map[string]any{row("192.168.1.10", "172.17.0.1", 1000+i, 4, 1)})
	}
	th := defaultScanThresholds()
	th.Enabled = true
	if found := d.Take(th); len(found) != 0 {
		t.Fatalf("本机到本机不应检出，实际 %d 条", len(found))
	}
}

func TestScanDetectMultiPortSuppressed(t *testing.T) {
	d := newTestDetector("192.168.1.10")
	// 4 个不同端口各打 60 个 IP：端口种类超过 MaxPorts(3)，
	// 此时单端口规则各自报会变成 4 条噪音，应整体抑制
	ports := []int{21, 22, 23, 25}
	for _, p := range ports {
		for i := 0; i < 60; i++ {
			d.Observe([]map[string]any{row("192.168.1.10", "203.0.113."+strconv.Itoa(i), p, 4, 1)})
		}
	}
	th := defaultScanThresholds()
	th.Enabled = true
	if found := d.Take(th); len(found) != 0 {
		t.Fatalf("多端口扫描应被抑制，实际 %d 条", len(found))
	}
}

func TestScanDetectSampleCapped(t *testing.T) {
	d := newTestDetector("192.168.1.10")
	for i := 0; i < 200; i++ {
		d.Observe([]map[string]any{row("192.168.1.10", "203.0.113."+strconv.Itoa(i), 22, 4, 1)})
	}
	th := defaultScanThresholds()
	th.Enabled = true
	found := d.Take(th)
	if len(found) != 1 {
		t.Fatalf("应检出 1 条，实际 %d 条", len(found))
	}
	sample := found[0].Extra["samplePeers"].([]string)
	if len(sample) != th.SampleSize {
		t.Errorf("样本数应被限制为 %d，实际 %d", th.SampleSize, len(sample))
	}
}

func TestScanDetectWindowReset(t *testing.T) {
	d := newTestDetector("192.168.1.10")
	for i := 0; i < 60; i++ {
		d.Observe([]map[string]any{row("192.168.1.10", "203.0.113."+strconv.Itoa(i), 22, 4, 1)})
	}
	th := defaultScanThresholds()
	th.Enabled = true
	if found := d.Take(th); len(found) != 1 {
		t.Fatalf("第一窗口应检出 1 条")
	}
	// 取走之后状态必须清空，否则下一轮会把上一轮的对端也算进去，
	// 导致"扫描停止后仍在报警"
	if found := d.Take(th); len(found) != 0 {
		t.Fatalf("第二窗口无新数据不应检出，实际 %d 条", len(found))
	}
}

func TestScanDetectExemptPortsParsing(t *testing.T) {
	cfg := defaultConfig(".")
	cfg.ScanExemptPorts = "53, 123 ,bad,99999,-1,161"
	th := scanThresholdsFrom(cfg)
	for _, p := range []uint16{53, 123, 161} {
		if _, ok := th.ExemptPorts[p]; !ok {
			t.Errorf("端口 %d 应在豁免表中", p)
		}
	}
	// 99999 超 uint16 范围，解析时已被丢弃；这里断言豁免表里
	// 只有合法的那几个，没有多余项
	if len(th.ExemptPorts) != 3 {
		t.Errorf("豁免表应只有 53/123/161 三项，实际 %d 项: %v", len(th.ExemptPorts), th.ExemptPorts)
	}
}

func TestScanDetectExemptPortsAllGarbage(t *testing.T) {
	cfg := defaultConfig(".")
	cfg.ScanExemptPorts = "bad,worse"
	th := scanThresholdsFrom(cfg)
	// 全是垃圾值时应保留默认豁免表，而不是"没有豁免"
	// 后者会让 DNS/NTP 立刻误报
	if _, ok := th.ExemptPorts[53]; !ok {
		t.Error("解析全失败时应保留默认豁免表")
	}
}

func TestScanDetectDefaultsDisabled(t *testing.T) {
	cfg := defaultConfig(".")
	if cfg.ScanDetectEnabled {
		t.Error("扫描检测默认必须是关闭的：阈值未经实盘校准就打开会制造误报")
	}
	if th := scanThresholdsFrom(cfg); th.Enabled {
		t.Error("阈值结构里的 Enabled 默认也应为 false")
	}
}

func TestScanDetectSummaryMentionsDirection(t *testing.T) {
	d := newTestDetector("192.168.1.10")
	for i := 0; i < 60; i++ {
		d.Observe([]map[string]any{row("203.0.113."+strconv.Itoa(i), "192.168.1.10", 22, 4, 1)})
	}
	th := defaultScanThresholds()
	th.Enabled = true
	found := d.Take(th)
	if len(found) != 1 {
		t.Fatal("应检出 1 条")
	}
	// 入站扫描的文案必须说清"本机被扫"，而不是"本机在扫"
	summary := found[0].Summary
	if !strings.Contains(summary, "被") || !strings.Contains(summary, "22") {
		t.Errorf("入站扫描文案应说明被扫描与端口，实际: %s", summary)
	}
}
