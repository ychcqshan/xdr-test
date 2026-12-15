package main

import (
	"encoding/json"
	"sync"
	"time"
)

func jsonMarshal(v any) ([]byte, error) {
	return json.Marshal(v)
}

func jsonUnmarshal(data []byte, v any) error {
	return json.Unmarshal(data, v)
}

type collectorStatus struct {
	Status    string `json:"status"`
	Count     int    `json:"count"`
	Reason    string `json:"reason,omitempty"`
	UpdatedAt string `json:"updatedAt"`
}

type Health struct {
	mu     sync.Mutex
	items  map[string]collectorStatus
	caps   map[string]any
}

func newHealth() *Health {
	return &Health{items: map[string]collectorStatus{}, caps: map[string]any{}}
}

func (h *Health) SetCaps(caps map[string]any) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.caps = caps
}

func (h *Health) Caps() map[string]any {
	h.mu.Lock()
	defer h.mu.Unlock()
	out := make(map[string]any, len(h.caps))
	for k, v := range h.caps {
		out[k] = v
	}
	return out
}

func (h *Health) Record(name, status string, count int, reason string) {
	if len(reason) > 300 {
		reason = reason[:300]
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	h.items[name] = collectorStatus{
		Status: status, Count: count, Reason: reason,
		UpdatedAt: time.Now().Format("2006-01-02T15:04:05"),
	}
}

func (h *Health) Snapshot() map[string]collectorStatus {
	h.mu.Lock()
	defer h.mu.Unlock()
	out := make(map[string]collectorStatus, len(h.items))
	for k, v := range h.items {
		out[k] = v
	}
	return out
}
