package main

import (
	"context"
	"encoding/binary"
	"fmt"
	"net"
	"os"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

func htons(v uint16) uint16 {
	return (v << 8) | (v >> 8)
}

type flowKey struct {
	src   string
	dst   string
	dport uint16
	proto uint8
}

type flowAgg struct {
	count  int
	sports map[uint16]struct{}
}

type DNSQuery struct {
	QueryDNSName string `json:"querydnsname"`
	Timestamp    string `json:"timestamp"`
}

type TrafficCollector struct {
	mu          sync.Mutex
	flows       map[flowKey]*flowAgg
	dns         []DNSQuery
	cancel      context.CancelFunc
	packets     uint64
	dropped     uint64
	available   bool
	startErr    string
	lastCollect time.Time
}

func newTrafficCollector() *TrafficCollector {
	return &TrafficCollector{flows: map[flowKey]*flowAgg{}}
}

func (t *TrafficCollector) Start(ctx context.Context) {
	if os.Geteuid() != 0 && !hasRawSocketCapability() {
		t.startErr = "缺少 CAP_NET_RAW/root，流量采集不可用"
		t.available = false
		return
	}
	fd, err := syscall.Socket(syscall.AF_PACKET, syscall.SOCK_RAW|syscall.SOCK_CLOEXEC, int(htons(0x0003)))
	if err != nil {
		t.startErr = fnvErr("打开 AF_PACKET 原始套接字失败", err)
		t.available = false
		return
	}
	if err := syscall.Bind(fd, &syscall.SockaddrLinklayer{Protocol: htons(0x0003)}); err != nil {
		syscall.Close(fd)
		t.startErr = fnvErr("绑定 AF_PACKET 失败", err)
		t.available = false
		return
	}
	tv := syscall.NsecToTimeval(int64(time.Second))
	_ = syscall.SetsockoptTimeval(fd, syscall.SOL_SOCKET, syscall.SO_RCVTIMEO, &tv)
	// 加大接收缓冲，降低高流量时丢包
	_ = syscall.SetsockoptInt(fd, syscall.SOL_SOCKET, syscall.SO_RCVBUF, 4*1024*1024)

	ctx2, cancel := context.WithCancel(ctx)
	t.cancel = cancel
	t.available = true
	go func() {
		defer syscall.Close(fd)
		buf := make([]byte, 65536)
		windowStart := time.Now()
		var windowPackets int
		for {
			select {
			case <-ctx2.Done():
				return
			default:
			}
			n, _, err := syscall.Recvfrom(fd, buf, 0)
			if err != nil {
				if err == syscall.EAGAIN || err == syscall.EWOULDBLOCK || err == syscall.EINTR {
					continue
				}
				select {
				case <-ctx2.Done():
					return
				default:
					time.Sleep(200 * time.Millisecond)
					continue
				}
			}
			if n <= 0 {
				continue
			}
			// 轻量限速：单核低配设备上每秒最多解析 2 万包，超出直接丢弃采样，避免 CPU 飙高
			if time.Since(windowStart) >= time.Second {
				windowStart = time.Now()
				windowPackets = 0
			}
			windowPackets++
			if windowPackets > 20000 {
				atomic.AddUint64(&t.dropped, 1)
				continue
			}
			atomic.AddUint64(&t.packets, 1)
			t.parseFrame(buf[:n])
		}
	}()
}

func fnvErr(msg string, err error) string {
	return msg + ": " + err.Error()
}

func (t *TrafficCollector) parseFrame(frame []byte) {
	if len(frame) < 14 {
		return
	}
	etherType := binary.BigEndian.Uint16(frame[12:14])
	offset := 14
	if etherType == 0x8100 && len(frame) >= 18 { // VLAN
		etherType = binary.BigEndian.Uint16(frame[16:18])
		offset = 18
	}
	switch etherType {
	case 0x0800:
		t.parseIPv4(frame[offset:])
	case 0x86DD:
		t.parseIPv6(frame[offset:])
	}
}

func (t *TrafficCollector) parseIPv4(pkt []byte) {
	if len(pkt) < 20 {
		return
	}
	ihl := int(pkt[0]&0x0f) * 4
	if ihl < 20 || len(pkt) < ihl {
		return
	}
	proto := pkt[9]
	src := net.IPv4(pkt[12], pkt[13], pkt[14], pkt[15]).String()
	dst := net.IPv4(pkt[16], pkt[17], pkt[18], pkt[19]).String()
	t.parseTransport(src, dst, proto, pkt[ihl:])
}

func (t *TrafficCollector) parseIPv6(pkt []byte) {
	if len(pkt) < 40 {
		return
	}
	proto := pkt[6]
	src := net.IP(pkt[8:24]).String()
	dst := net.IP(pkt[24:40]).String()
	t.parseTransport(src, dst, proto, pkt[40:])
}

func (t *TrafficCollector) parseTransport(src, dst string, proto uint8, l4 []byte) {
	sport, dport := uint16(0), uint16(0)
	switch proto {
	case 6: // TCP
		if len(l4) < 20 {
			return
		}
		sport = binary.BigEndian.Uint16(l4[0:2])
		dport = binary.BigEndian.Uint16(l4[2:4])
	case 17: // UDP
		if len(l4) < 8 {
			return
		}
		sport = binary.BigEndian.Uint16(l4[0:2])
		dport = binary.BigEndian.Uint16(l4[2:4])
		if dport == 53 {
			if q := parseDNSQuery(l4[8:]); q != "" {
				t.mu.Lock()
				if len(t.dns) < 100 {
					t.dns = append(t.dns, DNSQuery{QueryDNSName: q, Timestamp: isoTime(time.Now())})
				}
				t.mu.Unlock()
			}
		}
	default:
		return
	}
	key := flowKey{src: src, dst: dst, dport: dport, proto: proto}
	t.mu.Lock()
	if len(t.flows) > 200000 {
		t.mu.Unlock()
		return
	}
	agg := t.flows[key]
	if agg == nil {
		agg = &flowAgg{sports: map[uint16]struct{}{}}
		t.flows[key] = agg
	}
	agg.count++
	if len(agg.sports) < 4096 {
		agg.sports[sport] = struct{}{}
	}
	t.mu.Unlock()
}

func parseDNSQuery(pkt []byte) string {
	if len(pkt) < 12 {
		return ""
	}
	flags := binary.BigEndian.Uint16(pkt[2:4])
	if flags&0x8000 != 0 { // response, 只看查询
		return ""
	}
	qd := binary.BigEndian.Uint16(pkt[4:6])
	if qd == 0 {
		return ""
	}
	pos := 12
	labels := []string{}
	for pos < len(pkt) && len(labels) < 20 {
		l := int(pkt[pos])
		pos++
		if l == 0 {
			break
		}
		if l&0xc0 != 0 || pos+l > len(pkt) {
			return ""
		}
		labels = append(labels, strings.ToLower(string(pkt[pos:pos+l])))
		pos += l
	}
	if len(labels) == 0 {
		return ""
	}
	name := strings.Join(labels, ".")
	if len(name) > 253 {
		name = name[:253]
	}
	return name
}

// Collect 返回本周期增量聚合流量与 DNS 查询（口径与 Python 探针一致）
func (t *TrafficCollector) Collect() ([]map[string]any, []DNSQuery) {
	now := isoTime(time.Now())
	t.mu.Lock()
	rows := make([]map[string]any, 0, len(t.flows))
	for k, agg := range t.flows {
		rows = append(rows, map[string]any{
			"srcIp": k.src, "dstIp": k.dst, "dstPort": k.dport,
			"protocol": k.proto, "count": agg.count, "sessions": len(agg.sports),
			"timestamp": now,
		})
	}
	t.flows = map[flowKey]*flowAgg{}
	dns := append([]DNSQuery(nil), t.dns...)
	t.dns = nil
	t.mu.Unlock()
	sort.Slice(rows, func(i, j int) bool {
		return rows[i]["count"].(int) > rows[j]["count"].(int)
	})
	if len(rows) > 200 {
		rows = rows[:200]
	}
	return rows, dns
}

func (t *TrafficCollector) Stop() {
	if t.cancel != nil {
		t.cancel()
	}
}

func (t *TrafficCollector) Status() (bool, string) {
	return t.available, t.startErr
}

func (t *TrafficCollector) DebugString() string {
	return fmt.Sprintf("raw-traffic available=%v packets=%d dropped=%d err=%s",
		t.available, atomic.LoadUint64(&t.packets), atomic.LoadUint64(&t.dropped), t.startErr)
}
