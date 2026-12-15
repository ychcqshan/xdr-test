package main

import (
	"bufio"
	"encoding/json"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
)

// OfflineQueue 是有界、持久化的本地补传队列。
//
// 设计取舍：用追加写 NDJSON + flock + 临时文件原子替换，仅依赖 Go 标准库。
// 相比引入纯 Go SQLite（modernc.org/sqlite 体量大、loong64 支持需验证），
// 零依赖能保证 x86_64 / arm64 / loong64 一次交叉编译即出静态二进制；
// 队列语义（顺序补传、按天过期、行数/体积上限、损坏截断）与 SQLite 版一致。
type QueuedEvent struct {
	Endpoint  string          `json:"endpoint"`
	Payload   json.RawMessage `json:"payload"`
	CreatedAt time.Time       `json:"created_at"`
}

type OfflineQueue struct {
	path      string
	maxBytes  int64
	maxRows   int
	cacheDays int
	mu        sync.Mutex
}

func newOfflineQueue(dir string, maxMB, maxRows, cacheDays int) *OfflineQueue {
	if maxMB <= 0 {
		maxMB = 50
	}
	if maxRows < 1 {
		maxRows = 200000
	}
	if cacheDays < 1 {
		cacheDays = 7
	}
	return &OfflineQueue{
		path:      filepath.Join(dir, "event_queue.ndjson"),
		maxBytes:  int64(maxMB) * 1024 * 1024,
		maxRows:   maxRows,
		cacheDays: cacheDays,
	}
}

func (q *OfflineQueue) lockFile() (*os.File, error) {
	lockPath := q.path + ".lock"
	f, err := os.OpenFile(lockPath, os.O_CREATE|os.O_RDWR, 0600)
	if err != nil {
		return nil, err
	}
	if err := syscall.Flock(int(f.Fd()), syscall.LOCK_EX); err != nil {
		f.Close()
		return nil, err
	}
	return f, nil
}

func (q *OfflineQueue) Enqueue(endpoint string, payload []byte) error {
	q.mu.Lock()
	defer q.mu.Unlock()
	lock, err := q.lockFile()
	if err != nil {
		return err
	}
	defer func() {
		syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
		lock.Close()
	}()

	// 读取现有队列（同时顺带做损坏行过滤与过期清理）
	records, err := q.readAllLocked()
	if err != nil {
		return err
	}
	cutoff := time.Now().AddDate(0, 0, -q.cacheDays)
	kept := records[:0]
	for _, rec := range records {
		if !rec.CreatedAt.IsZero() && rec.CreatedAt.Before(cutoff) {
			continue
		}
		kept = append(kept, rec)
	}
	kept = append(kept, QueuedEvent{Endpoint: endpoint, Payload: json.RawMessage(payload), CreatedAt: time.Now()})
	// 行数超限：丢最旧
	if len(kept) > q.maxRows {
		kept = kept[len(kept)-q.maxRows:]
	}
	// 体积超限：按 80% 水位裁剪最旧记录，避免每条触发重写
	if data, _ := marshalQueue(kept); int64(len(data)) > q.maxBytes {
		target := q.maxRows * 8 / 10
		if target < 1 {
			target = 1
		}
		if len(kept) > target {
			kept = kept[len(kept)-target:]
		}
		for len(kept) > 1 {
			data, _ := marshalQueue(kept)
			if int64(len(data)) <= q.maxBytes*8/10 {
				break
			}
			kept = kept[1:]
		}
	}
	return q.writeAllLocked(kept)
}

func (q *OfflineQueue) marshalOne(rec QueuedEvent) ([]byte, error) {
	return json.Marshal(rec)
}

func marshalQueue(recs []QueuedEvent) ([]byte, error) {
	var b strings.Builder
	for _, r := range recs {
		line, err := json.Marshal(r)
		if err != nil {
			continue
		}
		b.Write(line)
		b.WriteByte('\n')
	}
	return []byte(b.String()), nil
}

func (q *OfflineQueue) readAllLocked() ([]QueuedEvent, error) {
	f, err := os.Open(q.path)
	if os.IsNotExist(err) {
		return nil, nil
	}
	if err != nil {
		return nil, err
	}
	defer f.Close()
	var records []QueuedEvent
	rd := bufio.NewReaderSize(f, 256*1024)
	for {
		line, err := rd.ReadBytes('\n')
		if len(line) > 0 {
			var rec QueuedEvent
			if json.Unmarshal(line, &rec) == nil && rec.Endpoint != "" {
				records = append(records, rec)
			}
			// 损坏行直接跳过，不阻塞其它缓存补传
		}
		if err == io.EOF {
			break
		}
		if err != nil {
			return records, err
		}
	}
	return records, nil
}

func (q *OfflineQueue) writeAllLocked(records []QueuedEvent) error {
	tmp := q.path + ".tmp"
	f, err := os.OpenFile(tmp, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0600)
	if err != nil {
		return err
	}
	w := bufio.NewWriterSize(f, 256*1024)
	for _, rec := range records {
		line, err := json.Marshal(rec)
		if err != nil {
			continue
		}
		if _, err := w.Write(line); err != nil {
			f.Close()
			os.Remove(tmp)
			return err
		}
		if err := w.WriteByte('\n'); err != nil {
			f.Close()
			os.Remove(tmp)
			return err
		}
	}
	if err := w.Flush(); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Sync(); err != nil {
		f.Close()
		os.Remove(tmp)
		return err
	}
	if err := f.Close(); err != nil {
		os.Remove(tmp)
		return err
	}
	return os.Rename(tmp, q.path)
}

// Drain 按批取出最早的记录；send 返回 true 表示已成功送达，应从队列移除。
// send 返回 false 时立即停止（网络仍不可用），保留未发送记录。
func (q *OfflineQueue) Drain(batch int, send func(endpoint string, payload []byte) bool) (sent int, remaining int, err error) {
	q.mu.Lock()
	defer q.mu.Unlock()
	lock, err := q.lockFile()
	if err != nil {
		return 0, 0, err
	}
	defer func() {
		syscall.Flock(int(lock.Fd()), syscall.LOCK_UN)
		lock.Close()
	}()

	records, err := q.readAllLocked()
	if err != nil {
		return 0, 0, err
	}
	if len(records) == 0 {
		return 0, 0, nil
	}
	cutoff := time.Now().AddDate(0, 0, -q.cacheDays)
	// 先丢弃过期事件（补传旧数据会污染时间线）
	filtered := records[:0]
	for _, rec := range records {
		if !rec.CreatedAt.IsZero() && rec.CreatedAt.Before(cutoff) {
			continue
		}
		filtered = append(filtered, rec)
	}
	records = filtered

	n := batch
	if n > len(records) {
		n = len(records)
	}
	idx := 0
	for idx < n {
		rec := records[idx]
		if !send(rec.Endpoint, []byte(rec.Payload)) {
			break
		}
		idx++
	}
	remainingRecords := records[idx:]
	if err := q.writeAllLocked(remainingRecords); err != nil {
		return idx, len(remainingRecords), fmt.Errorf("更新队列失败: %w", err)
	}
	return idx, len(remainingRecords), nil
}

func (q *OfflineQueue) Count() int {
	q.mu.Lock()
	defer q.mu.Unlock()
	records, _ := q.readAllLocked()
	return len(records)
}
