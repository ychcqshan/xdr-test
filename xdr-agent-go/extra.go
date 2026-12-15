package main

import (
	"context"
	"log"
	"path/filepath"
	"sync"
	"time"
)

// ExtraCollector 汇总软件盘点 / USB 设备 / 登录记录，按 collector.extra_interval 节流，
// 与 Python 探针 EXTRA 事件口径一致（softwares / usb_devices / logins + degraded）。
type ExtraCollector struct {
	baseDir   string
	interval  time.Duration
	logger    *log.Logger
	mu        sync.Mutex
	lastRun   time.Time
	softwares []SoftwareEntry
	usb       []USBEntry
	logins    []LoginEntry
	degraded  []string
	primed    bool
}

func newExtraCollector(baseDir string, interval int, logger *log.Logger) *ExtraCollector {
	if interval < 60 {
		interval = 600
	}
	return &ExtraCollector{
		baseDir:  baseDir,
		interval: time.Duration(interval) * time.Second,
		logger:   logger,
	}
}

func (e *ExtraCollector) refresh(ctx context.Context) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.primed && time.Since(e.lastRun) < e.interval {
		return
	}
	degraded := []string{}
	sw, swDeg := CollectSoftware()
	degraded = append(degraded, swDeg...)
	usbPath := filepath.Join(e.baseDir, "cache", "usb_history.json")
	usb, usbDeg := CollectUSB(usbPath)
	degraded = append(degraded, usbDeg...)
	logins, loginDeg := CollectLogins()
	degraded = append(degraded, loginDeg...)
	e.softwares = sw
	e.usb = usb
	e.logins = logins
	e.degraded = degraded
	e.lastRun = time.Now()
	e.primed = true
}

// Collect 返回一次 EXTRA 事件需要的全量数据（未经增量比对）
func (e *ExtraCollector) Collect(ctx context.Context) map[string]any {
	e.refresh(ctx)
	e.mu.Lock()
	defer e.mu.Unlock()
	sw := make([]map[string]any, 0, len(e.softwares))
	for _, s := range e.softwares {
		sw = append(sw, map[string]any{
			"name": s.Name, "version": s.Version, "installDate": s.InstallDate, "publisher": s.Publisher,
		})
	}
	usb := make([]map[string]any, 0, len(e.usb))
	for _, u := range e.usb {
		usb = append(usb, map[string]any{
			"name": u.Name, "deviceId": u.DeviceID, "serialNumber": u.SerialNumber,
			"lastSeen": u.LastSeen, "status": u.Status, "class": u.Class,
		})
	}
	logins := make([]map[string]any, 0, len(e.logins))
	for _, l := range e.logins {
		logins = append(logins, map[string]any{
			"userName": l.UserName, "terminal": l.Terminal, "host": l.Host,
			"loginTime": l.LoginTime, "status": l.Status,
		})
	}
	out := map[string]any{
		"softwares": sw, "usb_devices": usb, "logins": logins,
	}
	if len(e.degraded) > 0 {
		out["degraded"] = append([]string(nil), e.degraded...)
	}
	return out
}

func (e *ExtraCollector) Softwares() []SoftwareEntry {
	e.mu.Lock()
	defer e.mu.Unlock()
	out := make([]SoftwareEntry, len(e.softwares))
	copy(out, e.softwares)
	return out
}

func (e *ExtraCollector) Status() map[string]any {
	e.mu.Lock()
	defer e.mu.Unlock()
	out := map[string]any{
		"softwares": len(e.softwares), "usbDevices": len(e.usb), "logins": len(e.logins),
	}
	if !e.lastRun.IsZero() {
		out["lastRun"] = isoTime(e.lastRun)
	}
	if len(e.degraded) > 0 {
		out["degraded"] = append([]string(nil), e.degraded...)
	}
	return out
}
