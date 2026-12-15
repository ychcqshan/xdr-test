package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"
)

// IncrementalTracker 与 Python 探针 IncrementalManager 口径一致：
// 首次/超过 1 小时做 FULL，之后只报 ADD/UPDATE/REMOVE；状态持久化到 cache/incremental_state.json，
// 重启后不重复全量上报，异常时丢弃快照回到 FULL（宁可多报不可漏报）。
type IncrementalTracker struct {
	mu          sync.Mutex
	statePath   string
	state       map[string]map[string]map[string]any
	lastFull    map[string]int64
	saveErrSeen bool
}

func newIncrementalTracker(baseDir string) *IncrementalTracker {
	dir := filepath.Join(baseDir, "cache")
	_ = os.MkdirAll(dir, 0755)
	t := &IncrementalTracker{
		statePath: filepath.Join(dir, "incremental_state.json"),
		state:     map[string]map[string]map[string]any{},
		lastFull:  map[string]int64{},
	}
	t.load()
	return t
}

func (t *IncrementalTracker) load() {
	b, err := os.ReadFile(t.statePath)
	if err != nil {
		return
	}
	var disk struct {
		Categories map[string]map[string]map[string]any `json:"categories"`
		LastFull   map[string]int64                     `json:"last_full_sync"`
	}
	if err := json.Unmarshal(b, &disk); err != nil {
		return
	}
	if disk.Categories != nil {
		t.state = disk.Categories
	}
	if disk.LastFull != nil {
		t.lastFull = disk.LastFull
	}
}

func (t *IncrementalTracker) saveLocked() {
	disk := map[string]any{"categories": t.state, "last_full_sync": t.lastFull}
	b, err := json.Marshal(disk)
	if err != nil {
		return
	}
	tmp := t.statePath + ".tmp"
	if err := os.WriteFile(tmp, b, 0600); err != nil {
		return
	}
	_ = os.Rename(tmp, t.statePath)
}

// Diff 返回 reportType（FULL/INCREMENTAL/NONE）与差异条目。字段变化规则：
// cpuPercent / memoryPercent 这类波动指标不算 UPDATE；其余字段变化视为 UPDATE。
func (t *IncrementalTracker) Diff(category string, items []map[string]any, keyFields []string) (string, []map[string]any) {
	t.mu.Lock()
	defer t.mu.Unlock()
	now := time.Now().Unix()
	current := make(map[string]map[string]any, len(items))
	order := make([]string, 0, len(items))
	for _, it := range items {
		var sb strings.Builder
		for i, f := range keyFields {
			if i > 0 {
				sb.WriteByte('|')
			}
			sb.WriteString(anyToString(it[f]))
		}
		key := sb.String()
		if _, dup := current[key]; !dup {
			order = append(order, key)
		}
		current[key] = it
	}
	history, hasHist := t.state[category]
	last := t.lastFull[category]
	if !hasHist || len(history) == 0 || now-last > 3600 {
		t.state[category] = current
		t.lastFull[category] = now
		t.saveLocked()
		return "FULL", items
	}
	diff := make([]map[string]any, 0, 16)
	for _, key := range order {
		item := current[key]
		old, ok := history[key]
		if !ok {
			cp := cloneMap(item)
			cp["action"] = "ADD"
			diff = append(diff, cp)
			continue
		}
		changed := false
		for k, v := range item {
			if k == "cpuPercent" || k == "memoryPercent" {
				continue
			}
			if !jsonEqual(v, old[k]) {
				changed = true
				break
			}
		}
		if changed {
			cp := cloneMap(item)
			cp["action"] = "UPDATE"
			diff = append(diff, cp)
		}
	}
	for key, old := range history {
		if _, ok := current[key]; !ok {
			cp := cloneMap(old)
			cp["action"] = "REMOVE"
			diff = append(diff, cp)
		}
	}
	t.state[category] = current
	t.saveLocked()
	if len(diff) == 0 {
		return "NONE", nil
	}
	return "INCREMENTAL", diff
}

func cloneMap(in map[string]any) map[string]any {
	out := make(map[string]any, len(in))
	for k, v := range in {
		out[k] = v
	}
	return out
}

func jsonEqual(a, b any) bool {
	ba, err1 := json.Marshal(a)
	bb, err2 := json.Marshal(b)
	if err1 != nil || err2 != nil {
		return false
	}
	return string(ba) == string(bb)
}

func anyToString(v any) string {
	switch x := v.(type) {
	case string:
		return x
	case nil:
		return ""
	default:
		b, err := json.Marshal(x)
		if err != nil {
			return ""
		}
		return string(b)
	}
}
