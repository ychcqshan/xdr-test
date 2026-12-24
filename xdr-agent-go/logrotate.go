package main

// 日志轮转。
//
// 为什么自己写而不是引入 lumberjack：Go 探针的卖点是「零依赖、单文件二进制、
// 三架构交叉编译」，为了日志轮转引入一个第三方库得不偿失。这里只需要
// 按大小滚动 + 保留 N 个备份，逻辑不到 100 行。
//
// 与 Windows 版 Python 探针对齐：原来 Go 版只 O_APPEND 打开 agent.log，
// 无任何上限。稳定运行时增长很慢（心跳 5 分钟一条），但网络断开时
// postWithRetry 每 5 秒写一条"发送失败"，无人值守终端上会无限增长。
// Windows 版用 RotatingFileHandler(maxBytes=10MB, backupCount=5)，
// 这里给同样的默认值，可用 config.yaml 的 logging.max_bytes /
// logging.backup_count 覆盖。

import (
	"fmt"
	"os"
	"path/filepath"
	"sync"
)

const (
	defaultLogMaxBytes    = 10 * 1024 * 1024 // 10MB，与 Python 版 RotatingFileHandler 一致
	defaultLogBackupCount = 5
	minLogMaxBytes        = 64 * 1024 // 下限 64KB：测试与调试时可设小值，但别小到每行都滚
)

// rotatingWriter 是 io.Writer 的最小实现：写入前检查大小，超限则滚动。
//
// 并发安全：log.Logger 自身有互斥，但我们在 Close/滚动时也会动文件，
// 因此自己的 mu 不能省。
type rotatingWriter struct {
	mu        sync.Mutex
	path      string
	maxBytes  int64
	backups   int
	file      *os.File
	size      int64
	closeOnce sync.Once
}

// newRotatingWriter 打开（或创建）日志文件，若已存在则从当前大小续写。
// 即使这里返回 err，调用方也应退化为只写 stdout，不能因为日志打不开就不启动探针。
func newRotatingWriter(path string, maxBytes int64, backups int) (*rotatingWriter, error) {
	if maxBytes <= 0 {
		maxBytes = defaultLogMaxBytes
	}
	if maxBytes < minLogMaxBytes {
		maxBytes = minLogMaxBytes
	}
	if backups < 0 {
		backups = 0
	}
	if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
		return nil, err
	}
	w := &rotatingWriter{path: path, maxBytes: maxBytes, backups: backups}
	if err := w.open(); err != nil {
		return nil, err
	}
	return w, nil
}

func (w *rotatingWriter) open() error {
	f, err := os.OpenFile(w.path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0644)
	if err != nil {
		return err
	}
	st, err := f.Stat()
	if err != nil {
		f.Close()
		return err
	}
	w.file = f
	w.size = st.Size()
	return nil
}

func (w *rotatingWriter) Write(p []byte) (int, error) {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.file == nil {
		// 被 Close 之后仍可能有一次迟到的写（defer 顺序），静默丢弃比 panic 好
		return len(p), nil
	}
	// 先滚再写：这样单个超大条目也不会把文件顶到 maxBytes 之上太久。
	// 用 >= 而不是 >，让"正好写满"也触发滚动。
	if w.size > 0 && w.size+int64(len(p)) >= w.maxBytes {
		if err := w.rotate(); err != nil {
			// 滚动失败时继续写当前文件。宁可文件偏大，也不要丢日志——
			// 日志是排查线上问题的唯一线索。
			fmt.Fprintf(os.Stderr, "日志轮转失败（继续写入当前文件）: %v\n", err)
		}
	}
	n, err := w.file.Write(p)
	w.size += int64(n)
	return n, err
}

// rotate 把当前文件改名为 .1，旧的 .1→.2、.2→.3……
//
// 注意 rename 之后必须重新 open：老 *os.File 仍指向已改名的 inode，
// 继续写会写进备份文件里，而且当前路径会一直不存在。
func (w *rotatingWriter) rotate() error {
	if w.file != nil {
		if err := w.file.Close(); err != nil {
			return err
		}
		w.file = nil
	}
	if w.backups > 0 {
		// 从最老的开始挪，避免互相覆盖
		for i := w.backups - 1; i >= 1; i-- {
			old := fmt.Sprintf("%s.%d", w.path, i)
			newer := fmt.Sprintf("%s.%d", w.path, i+1)
			if _, err := os.Stat(old); err == nil {
				_ = os.Rename(old, newer)
			}
		}
		if _, err := os.Stat(w.path); err == nil {
			if err := os.Rename(w.path, w.path+".1"); err != nil {
				// rename 失败（跨设备/权限）时回退到截断，保证不触发无限增长
				if f, oerr := os.OpenFile(w.path, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0644); oerr == nil {
					f.Close()
				}
			}
		}
	} else {
		if err := os.Remove(w.path); err != nil && !os.IsNotExist(err) {
			// 无备份时直接删；删不掉就截断
			if f, oerr := os.OpenFile(w.path, os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0644); oerr == nil {
				f.Close()
			}
		}
	}
	return w.open()
}

// Close 幂等：main 里 defer 一次，测试里也可能显式关一次。
func (w *rotatingWriter) Close() error {
	var err error
	w.closeOnce.Do(func() {
		w.mu.Lock()
		defer w.mu.Unlock()
		if w.file != nil {
			err = w.file.Close()
			w.file = nil
		}
	})
	return err
}
