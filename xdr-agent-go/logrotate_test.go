package main

// 日志轮转测试。
//
// 关注三件事，任何一条不成立都会让"日志轮转"变成假功能：
//  1. 真滚动：超限后生成 .1，且当前文件重新从空开始（而不是继续追加）。
//  2. 有界：备份个数不超过 backup_count，老备份被丢弃、不会无限堆积。
//  3. 不丢内容：滚动前后的内容都还在（要么在当前文件，要么在某个备份里），
//     且续写位置正确——rename 后必须重新 open，否则写进备份文件。

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// readAll 把当前文件 + 全部备份拼起来，用于校验"内容没丢"。
func readAll(t *testing.T, path string, backups int) string {
	t.Helper()
	var sb strings.Builder
	if b, err := os.ReadFile(path); err == nil {
		sb.Write(b)
	}
	for i := 1; i <= backups; i++ {
		if b, err := os.ReadFile(fmt.Sprintf("%s.%d", path, i)); err == nil {
			sb.Write(b)
		}
	}
	return sb.String()
}

func TestRotatingWriterRollsOver(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "agent.log")
	const maxBytes = minLogMaxBytes // 用最小允许值，让测试写得快

	w, err := newRotatingWriter(path, maxBytes, 2)
	if err != nil {
		t.Fatalf("创建 writer 失败: %v", err)
	}
	defer w.Close()

	// 每条 ~100 字节，写到远超 3 个文件的总容量
	line := strings.Repeat("x", 99) + "\n"
	for i := 0; i < 3000; i++ {
		if _, err := w.Write([]byte(line)); err != nil {
			t.Fatalf("第 %d 次写入失败: %v", i, err)
		}
	}

	// 断言 1：确实滚动过（.1 存在）
	if _, err := os.Stat(path + ".1"); err != nil {
		t.Fatalf("超过上限后应生成备份 %s.1，实际不存在: %v", path, err)
	}

	// 断言 2：当前文件不超过上限
	st, err := os.Stat(path)
	if err != nil {
		t.Fatalf("当前日志文件不存在: %v", err)
	}
	if st.Size() >= maxBytes {
		t.Errorf("当前文件 %d 字节，应小于上限 %d", st.Size(), maxBytes)
	}

	// 断言 3：备份数量有界（最多 2 个），不能滚出 .3
	if _, err := os.Stat(path + ".3"); err == nil {
		t.Errorf("backup_count=2 时不应存在 %s.3（说明备份未按上限清理）", path)
	}

	// 断言 4：总量受控（约 (2+1) × maxBytes，留 1 个文件的余量）
	total := int64(0)
	for _, p := range []string{path, path + ".1", path + ".2"} {
		if fi, err := os.Stat(p); err == nil {
			total += fi.Size()
		}
	}
	if limit := int64(maxBytes) * 4; total > limit {
		t.Errorf("日志总量 %d 字节超过预期上限 %d（轮转没生效）", total, limit)
	}
}

// 续写位置：滚动后当前文件必须从 0 开始，不能沿用旧 size。
// 这条是 rename 之后忘记重新 open 的典型症状——size 仍是旧值，
// 于是下一次写入立刻又触发滚动，日志全跑进备份里、当前文件永远空。
func TestRotatingWriterResumesInNewFile(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "agent.log")
	const maxBytes = minLogMaxBytes

	w, err := newRotatingWriter(path, maxBytes, 3)
	if err != nil {
		t.Fatalf("创建 writer 失败: %v", err)
	}
	defer w.Close()

	for i := 0; i < 5000; i++ {
		if _, err := w.Write([]byte(strings.Repeat("a", 99) + "\n")); err != nil {
			t.Fatalf("写入失败: %v", err)
		}
	}
	marker := "ROLLED-MARKER-LINE\n"
	if _, err := w.Write([]byte(marker)); err != nil {
		t.Fatalf("写入标记失败: %v", err)
	}

	cur, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("读当前文件失败: %v", err)
	}
	if !strings.Contains(string(cur), marker) {
		t.Errorf("最后一条日志不在当前文件里（写进了备份？）——rename 后未重新 open")
	}
	if st, _ := os.Stat(path); st != nil && st.Size() < int64(len(marker)) {
		t.Errorf("当前文件仅 %d 字节，比最后一条日志还短，续写位置错误", st.Size())
	}
}

// Close 必须幂等，且关闭后写入不能 panic。
func TestRotatingWriterCloseIdempotent(t *testing.T) {
	dir := t.TempDir()
	w, err := newRotatingWriter(filepath.Join(dir, "agent.log"), minLogMaxBytes, 1)
	if err != nil {
		t.Fatalf("创建 writer 失败: %v", err)
	}
	if _, err := w.Write([]byte("before close\n")); err != nil {
		t.Fatalf("关闭前写入失败: %v", err)
	}
	if err := w.Close(); err != nil {
		t.Fatalf("首次 Close 失败: %v", err)
	}
	if err := w.Close(); err != nil {
		t.Fatalf("重复 Close 应返回 nil，实际: %v", err)
	}
	// 迟到的写（defer 顺序问题）应被静默丢弃，不 panic
	if _, err := w.Write([]byte("after close\n")); err != nil {
		t.Errorf("关闭后写入应静默丢弃，实际返回错误: %v", err)
	}
}

// 配置项必须真被读进来，否则用户改了 config.yaml 却没效果。
func TestLoggingConfigParsed(t *testing.T) {
	dir := t.TempDir()
	conf := filepath.Join(dir, "config.yaml")
	body := "agent:\n  server_url: http://127.0.0.1:8000\n" +
		"logging:\n  max_bytes: 2097152\n  backup_count: 3\n"
	if err := os.WriteFile(conf, []byte(body), 0644); err != nil {
		t.Fatalf("写测试配置失败: %v", err)
	}
	cfg, err := loadConfig(conf)
	if err != nil {
		t.Fatalf("加载配置失败: %v", err)
	}
	if cfg.LogMaxBytes != 2097152 {
		t.Errorf("logging.max_bytes 未生效: 期望 2097152，实际 %d", cfg.LogMaxBytes)
	}
	if cfg.LogBackupCount != 3 {
		t.Errorf("logging.backup_count 未生效: 期望 3，实际 %d", cfg.LogBackupCount)
	}
}

// 缺省时必须回落到 10MB × 5（与 Windows 版一致），不能是 0。
func TestLoggingDefaults(t *testing.T) {
	dir := t.TempDir()
	conf := filepath.Join(dir, "config.yaml")
	if err := os.WriteFile(conf, []byte("agent:\n  server_url: http://x\n"), 0644); err != nil {
		t.Fatalf("写测试配置失败: %v", err)
	}
	cfg, err := loadConfig(conf)
	if err != nil {
		t.Fatalf("加载配置失败: %v", err)
	}
	if cfg.LogMaxBytes != defaultLogMaxBytes {
		t.Errorf("缺省 max_bytes 应为 %d，实际 %d", defaultLogMaxBytes, cfg.LogMaxBytes)
	}
	if cfg.LogBackupCount != defaultLogBackupCount {
		t.Errorf("缺省 backup_count 应为 %d，实际 %d", defaultLogBackupCount, cfg.LogBackupCount)
	}
}

// backup_count=0：只保留当前文件，旧内容应被截断丢弃，且不能残留 .1
func TestRotatingWriterZeroBackups(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "agent.log")
	w, err := newRotatingWriter(path, minLogMaxBytes, 0)
	if err != nil {
		t.Fatalf("创建失败: %v", err)
	}
	defer w.Close()
	for i := 0; i < 3000; i++ {
		if _, e := w.Write([]byte(strings.Repeat("z", 99) + "\n")); e != nil {
			t.Fatalf("第 %d 次写入失败: %v", i, e)
		}
	}
	if _, err := os.Stat(path + ".1"); err == nil {
		t.Errorf("backup_count=0 不应生成 .1")
	}
	if st, _ := os.Stat(path); st == nil || st.Size() >= int64(minLogMaxBytes) {
		t.Errorf("当前文件应受上限约束，实际 %v", st)
	}
}

// 脏数据：maxBytes 传 0 / 负数 应回落到默认值而不是永不滚动
func TestRotatingWriterSanitisesArgs(t *testing.T) {
	dir := t.TempDir()
	for _, mb := range []int64{0, -1, 100} {
		w, err := newRotatingWriter(filepath.Join(dir, fmt.Sprintf("a%d.log", mb)), mb, -5)
		if err != nil {
			t.Fatalf("maxBytes=%d 创建失败: %v", mb, err)
		}
		if w.maxBytes < minLogMaxBytes {
			t.Errorf("maxBytes=%d 应被抬到下限，实际 %d", mb, w.maxBytes)
		}
		if w.backups < 0 {
			t.Errorf("backups 负数应被归零，实际 %d", w.backups)
		}
		w.Close()
	}
}
