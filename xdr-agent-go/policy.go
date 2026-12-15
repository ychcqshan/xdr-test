package main

import (
	"context"
	"log"
	"strings"
	"sync"
	"time"
)

// PolicyManager 定时拉取生效策略（AGENT > GROUP > GLOBAL 由服务端算好），
// 只应用本探针真正能执行的字段：
//   - commands.minLevel / commands.rules  -> AuditMonitor
//   - alert.minLevel                      -> 告警上报阈值
// 其它字段（uint 管控、勒索诱饵等）在 Linux 上不支持，记录后忽略，不阻断。
// 拉取失败时保留上一次生效策略，不清空。
type PolicyManager struct {
	comm   *Comm
	audit  *AuditMonitor
	logger *log.Logger

	mu            sync.Mutex
	lastVersion   any
	alertMinLevel string
	lastSyncAt    time.Time
	lastErr       string
	applied       bool
}

func newPolicyManager(comm *Comm, audit *AuditMonitor, logger *log.Logger) *PolicyManager {
	return &PolicyManager{comm: comm, audit: audit, logger: logger, alertMinLevel: "MEDIUM"}
}

func (p *PolicyManager) Sync(ctx context.Context) {
	if p.comm.cfg.AgentID == "" {
		return
	}
	version, content, err := p.comm.GetEffectivePolicy(ctx)
	if err != nil {
		p.mu.Lock()
		p.lastErr = err.Error()
		p.mu.Unlock()
		p.logger.Printf("拉取生效策略失败（保留上次策略）: %v", err)
		return
	}
	if content == nil {
		p.mu.Lock()
		p.lastSyncAt = time.Now()
		p.lastErr = ""
		p.mu.Unlock()
		return
	}
	p.mu.Lock()
	same := p.applied && version != nil && jsonEqual(version, p.lastVersion)
	p.mu.Unlock()
	if same {
		return
	}
	if p.audit != nil {
		p.audit.applyPolicy(content)
	}
	if alert, ok := content["alert"].(map[string]any); ok {
		if lv, ok := alert["minLevel"].(string); ok {
			up := strings.ToUpper(strings.TrimSpace(lv))
			if levelOrder[up] > 0 {
				p.mu.Lock()
				p.alertMinLevel = up
				p.mu.Unlock()
			}
		}
	}
	if usb, ok := content["usb"]; ok {
		_ = usb
		p.logger.Printf("收到 USB 管控策略，但 Linux 探针当前不支持 USB 存储管控，已忽略该字段")
	}
	p.mu.Lock()
	p.lastVersion = version
	p.applied = true
	p.lastSyncAt = time.Now()
	p.lastErr = ""
	p.mu.Unlock()
	p.logger.Printf("已应用服务端策略 version=%v", version)
}

func (p *PolicyManager) AlertMinLevel() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.alertMinLevel == "" {
		return "MEDIUM"
	}
	return p.alertMinLevel
}

func (p *PolicyManager) Status() map[string]any {
	p.mu.Lock()
	defer p.mu.Unlock()
	out := map[string]any{
		"applied":       p.applied,
		"version":       p.lastVersion,
		"alertMinLevel": p.alertMinLevel,
		"lastError":     p.lastErr,
	}
	if !p.lastSyncAt.IsZero() {
		out["lastSyncAt"] = isoTime(p.lastSyncAt)
	}
	return out
}
