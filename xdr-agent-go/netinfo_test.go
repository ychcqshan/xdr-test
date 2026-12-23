package main

// 主网卡识别测试（2026-12-23 修复 AGENT-FEFAE74DE21A406B 上报 APIPA 的缺陷）。
//
// 只测纯函数 scoreNIC / isAPIPA / isLoopback。primaryIPAndMAC 依赖真实网卡与
// 路由表，属于集成行为，用真实环境跑（见 scripts/netinfo_test.py 的同名思路）。
//
// 跑法（必须在 Linux 上）：
//     cd xdr-agent-go && go test -run TestScoreNIC -v

import "testing"

func TestIsAPIPA(t *testing.T) {
	cases := []struct {
		ip   string
		want bool
	}{
		{"169.254.131.237", true}, // 现场那个地址
		{"169.254.0.1", true},
		{"192.168.1.50", false},
		{"10.0.0.9", false},
		{"127.0.0.1", false},
		{"", false},
	}
	for _, c := range cases {
		if got := isAPIPA(c.ip); got != c.want {
			t.Errorf("isAPIPA(%q) = %v, want %v", c.ip, got, c.want)
		}
	}
}

func TestIsLoopback(t *testing.T) {
	if !isLoopback("127.0.0.1") {
		t.Error("127.0.0.1 应判为回环")
	}
	if isLoopback("192.168.1.50") {
		t.Error("192.168.1.50 不应判为回环")
	}
}

func TestScoreNIC(t *testing.T) {
	phyUp := nicInfo{name: "enp3s0", up: true, ip: "192.168.1.60"}
	docker := nicInfo{name: "docker0", up: true, ip: "172.17.0.1"}
	apipa := nicInfo{name: "enp3s0", up: true, ip: "169.254.131.237"}
	down := nicInfo{name: "eth0", up: false, ip: "192.168.1.50"}
	bridge := nicInfo{name: "br-abc123", up: true, ip: "172.18.0.1"}
	tun := nicInfo{name: "tun0", up: true, ip: "10.8.0.6"}

	if !(scoreNIC(phyUp) > scoreNIC(docker)) {
		t.Errorf("物理网卡应胜过 docker0: %d vs %d", scoreNIC(phyUp), scoreNIC(docker))
	}
	if !(scoreNIC(phyUp) > scoreNIC(apipa)) {
		t.Errorf("正常地址应胜过 APIPA: %d vs %d", scoreNIC(phyUp), scoreNIC(apipa))
	}
	if !(scoreNIC(phyUp) > scoreNIC(down)) {
		t.Errorf("Up 的网卡应胜过 Down 的: %d vs %d", scoreNIC(phyUp), scoreNIC(down))
	}
	if !(scoreNIC(phyUp) > scoreNIC(bridge)) {
		t.Errorf("物理网卡应胜过网桥: %d vs %d", scoreNIC(phyUp), scoreNIC(bridge))
	}
	// VPN 隧道降权但仍可作候选，不该被判成比 APIPA 更差
	if scoreNIC(tun) <= scoreNIC(apipa) {
		t.Errorf("VPN 应优于 APIPA: %d vs %d", scoreNIC(tun), scoreNIC(apipa))
	}
}

func TestScoreNICPhysicalPrefix(t *testing.T) {
	// Linux predictable name 与内核传统名都要拿到物理网卡加权
	names := []string{"enp3s0", "ens33", "eno1", "eth0", "wlp2s0", "enx001122334455"}
	for _, n := range names {
		phy := nicInfo{name: n, up: true, ip: "192.168.1.60"}
		virt := nicInfo{name: "docker0", up: true, ip: "172.17.0.1"}
		if scoreNIC(phy) <= scoreNIC(virt) {
			t.Errorf("%s 应被判为物理网卡并加权 (score=%d, docker=%d)",
				n, scoreNIC(phy), scoreNIC(virt))
		}
	}
}
