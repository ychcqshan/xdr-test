package main

// 发行版识别测试：用真实发行版的 release 文件内容做断言。
//
// 为什么要专门测这个：麒麟适配的坑几乎全在"release 文件长什么样"。
// 银河麒麟 V10 服务器版没有 /etc/os-release，只有 /etc/kylin-release，
// 内容是裸文本而非 key=value。只读 os-release 的实现会静默退化成 LINUX，
// 影响资产页展示、按 OS 分流的策略与合规基线，且不报错、事后极难归因。

import (
	"os"
	"path/filepath"
	"testing"
)

func writeTemp(t *testing.T, name, content string) string {
	t.Helper()
	dir := t.TempDir()
	p := filepath.Join(dir, name)
	if err := os.WriteFile(p, []byte(content), 0o644); err != nil {
		t.Fatalf("write %s: %v", name, err)
	}
	return p
}

func TestDistroRecognition(t *testing.T) {
	cases := []struct {
		name       string
		files      map[string]string // 文件名 -> 内容
		wantOSType string
		wantVer    string
		wantID     string
	}{
		{
			name: "银河麒麟 V10 SP1 标准 os-release",
			files: map[string]string{"os-release": `NAME="Kylin Linux Advanced Server"
VERSION="V10 (Sword)"
ID="kylin"
VERSION_ID="V10"
PRETTY_NAME="Kylin Linux Advanced Server V10 (Sword)"
ID_LIKE="fedora"
`},
			wantOSType: "KYLIN", wantVer: "V10", wantID: "kylin",
		},
		{
			name: "银河麒麟 V10 服务器版：只有 kylin-release 裸文本",
			files: map[string]string{"kylin-release": "Kylin Linux Advanced Server release V10 (Sword)\n"},
			wantOSType: "KYLIN", wantVer: "V10", wantID: "kylin",
		},
		{
			name:       "中标麒麟 NeoKylin：只有 neokylin-release",
			files:      map[string]string{"neokylin-release": "NeoKylin Linux Server release 7.6 (x86_64)\n"},
			wantOSType: "KYLIN", wantVer: "7.6", wantID: "kylin",
		},
		{
			name:       "麒麟桌面版：NAME 含中文「麒麟」",
			files:      map[string]string{"kylin-release": "银河麒麟桌面操作系统 V10\n"},
			wantOSType: "KYLIN", wantVer: "V10", wantID: "kylin",
		},
		{
			name:       "内网非标镜像：只有 redhat-release",
			files:      map[string]string{"redhat-release": "CentOS Linux release 7.9.2009 (Core)\n"},
			wantOSType: "LINUX", wantVer: "7.9.2009", wantID: "",
		},
		{
			name: "统信 UOS",
			files: map[string]string{"os-release": `ID=uos
VERSION_ID="20"
PRETTY_NAME="UnionTech OS Server 20"
`},
			wantOSType: "UOS", wantVer: "20", wantID: "uos",
		},
		{
			name: "openEuler",
			files: map[string]string{"os-release": `ID="openEuler"
VERSION_ID="22.03"
PRETTY_NAME="openEuler 22.03 LTS"
`},
			wantOSType: "EULER", wantVer: "22.03", wantID: "openEuler",
		},
		{
			name:       "os-release 与 kylin-release 同时存在：优先 os-release",
			files:      map[string]string{"os-release": "ID=kylin\nVERSION_ID=\"V10\"\nPRETTY_NAME=\"Kylin V10\"\n", "kylin-release": "Kylin Linux release V9\n"},
			wantOSType: "KYLIN", wantVer: "V10", wantID: "kylin",
		},
	}

	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			// 按 releaseFiles 的优先级顺序构造路径列表
			paths := make([]string, 0, len(releaseFiles))
			for _, p := range releaseFiles {
				if content, ok := c.files[filepath.Base(p)]; ok {
					paths = append(paths, writeTemp(t, filepath.Base(p), content))
				}
			}
			rel := loadReleaseFrom(paths)
			info := buildOSInfo(rel)

			if info.OsType != c.wantOSType {
				t.Errorf("osType = %q, want %q (rel=%v)", info.OsType, c.wantOSType, rel)
			}
			if info.OsVersion != c.wantVer {
				t.Errorf("osVersion = %q, want %q", info.OsVersion, c.wantVer)
			}
			if info.DistroID != c.wantID {
				t.Errorf("distroId = %q, want %q", info.DistroID, c.wantID)
			}
		})
	}
}

// 裸文本里抠版本号必须稳，否则麒麟的 V10 会被解析成 10 或被内核版本顶替
func TestReleaseVersionExtraction(t *testing.T) {
	cases := map[string]string{
		// 麒麟的官方版本号写法带 V（V10/V10 SP1），必须原样保留：
		// 剥成 "10" 会和"内核 10"混淆，也过不了按 OS 版本分流的策略匹配。
		"Kylin Linux Advanced Server release V10 (Sword)": "V10",
		"NeoKylin Linux Server release 7.6 (x86_64)":      "7.6",
		"银河麒麟桌面操作系统 V10":                                 "V10",
		"CentOS Linux release 7.9.2009 (Core)":            "7.9.2009",
	}
	for line, want := range cases {
		rel := parseReleaseFile(writeTemp(t, "r", line+"\n"))
		info := buildOSInfo(rel)
		if info.OsVersion != want {
			t.Errorf("%q -> version %q, want %q", line, info.OsVersion, want)
		}
	}
}
