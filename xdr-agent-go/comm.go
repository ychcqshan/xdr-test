package main

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"
)

type Comm struct {
	cfg     Config
	http    *http.Client
	token   string
	queue   *OfflineQueue
	logger  *log.Logger
	mu      sync.RWMutex
	regMu   sync.Mutex
	lastReg time.Time
	// 401 重注册接口等
}

func newComm(cfg Config, logger *log.Logger) *Comm {
	transport := &http.Transport{
		Proxy:               nil, // 默认直连，不读环境变量代理（避免终端代理软件劫持管控流量）
		MaxIdleConns:        16,
		MaxIdleConnsPerHost: 8,
		IdleConnTimeout:     60 * time.Second,
	}
	// TLS 配置必须落在 Transport 上，而不是逐次请求传：
	// 上报、轮询、升级包下载、401 重注册走的是同一个 Transport，
	// 只在某几处设置会出现"部分链路校验、部分不校验"，比统一不校验更难审计。
	if cfg.CABundle != "" {
		if pem, err := os.ReadFile(cfg.CABundle); err == nil {
			pool := x509.NewCertPool()
			if pool.AppendCertsFromPEM(pem) {
				transport.TLSClientConfig = &tls.Config{
					RootCAs:    pool,
					MinVersion: tls.VersionTLS12,
				}
				logger.Printf("已加载自定义 CA 证书: %s", cfg.CABundle)
			} else {
				logger.Printf("CA 证书解析失败（内容不是 PEM 格式）: %s，回落到系统信任库", cfg.CABundle)
			}
		} else {
			// 这是部署事故级问题：证书读不到，若服务端是自签证书，所有上报都会失败。
			logger.Printf("CA 证书读取失败: %v（路径 %s），回落到系统信任库", err, cfg.CABundle)
		}
	}
	if !cfg.VerifyTLS {
		if transport.TLSClientConfig == nil {
			transport.TLSClientConfig = &tls.Config{}
		}
		transport.TLSClientConfig.InsecureSkipVerify = true
		logger.Printf("已关闭 TLS 证书校验（agent.verify_tls=false）：链路可被中间人解密与篡改")
	}
	timeout := time.Duration(cfg.Timeout) * time.Second
	if timeout <= 0 {
		timeout = 15 * time.Second
	}
	return &Comm{
		cfg:    cfg,
		http:   &http.Client{Timeout: timeout, Transport: transport},
		token:  readToken(cfg),
		queue:  newOfflineQueue(cfg.BaseDir, cfg.CacheMaxMB, cfg.CacheMaxRows, cfg.CacheDays),
		logger: logger,
	}
}

func (c *Comm) getToken() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.token
}

// GetAgentID 返回当前 agent_id（首次注册后由 Comm 自动生成并回写，Agent 侧不能缓存旧值）
func (c *Comm) GetAgentID() string {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.cfg.AgentID
}

func generateAgentID() string {
	b := make([]byte, 8)
	_, _ = rand.Read(b)
	return "AGENT-" + strings.ToUpper(hex.EncodeToString(b))
}

type apiEnvelope struct {
	Code    int             `json:"code"`
	Message string          `json:"message"`
	Data    json.RawMessage `json:"data"`
}

// doJSON 统一请求入口。withAuth=false 用于注册这类不需要令牌的请求。
// enrollHeader 为 true 时附带注册凭证（仅注册请求需要）。
func (c *Comm) doJSON(ctx context.Context, method, endpoint string, query url.Values, body []byte, timeout time.Duration, withAuth bool) (int, []byte, error) {
	return c.doJSONWith(ctx, method, endpoint, query, body, timeout, withAuth, false)
}

func (c *Comm) doJSONWith(ctx context.Context, method, endpoint string, query url.Values, body []byte, timeout time.Duration, withAuth, enrollHeader bool) (int, []byte, error) {
	u := c.cfg.ServerURL + endpoint
	if len(query) > 0 {
		u += "?" + query.Encode()
	}
	var reader io.Reader
	if body != nil {
		reader = bytes.NewReader(body)
	}
	req, err := http.NewRequestWithContext(ctx, method, u, reader)
	if err != nil {
		return 0, nil, err
	}
	if body != nil {
		req.Header.Set("Content-Type", "application/json")
	}
	if enrollHeader && c.cfg.EnrollSecret != "" {
		req.Header.Set("X-Enroll-Secret", c.cfg.EnrollSecret)
	}
	if withAuth {
		c.mu.RLock()
		token := c.token
		c.mu.RUnlock()
		if token != "" {
			req.Header.Set("Authorization", "Bearer "+token)
		}
	}
	client := c.http
	if timeout > 0 && timeout != c.http.Timeout {
		clone := *c.http
		clone.Timeout = timeout
		client = &clone
	}
	resp, err := client.Do(req)
	if err != nil {
		return 0, nil, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 4*1024*1024))
	if err != nil {
		return resp.StatusCode, nil, err
	}
	return resp.StatusCode, data, nil
}

// request 带 401 自动重注册并重试一次（每次业务请求最多触发一次）
func (c *Comm) request(ctx context.Context, method, endpoint string, query url.Values, body []byte) (int, []byte, error) {
	status, data, err := c.doJSON(ctx, method, endpoint, query, body, 0, true)
	if err != nil {
		return status, data, err
	}
	if status == http.StatusUnauthorized {
		if c.tryRegister(ctx) {
			return c.doJSON(ctx, method, endpoint, query, body, 0, true)
		}
	}
	return status, data, nil
}

func (c *Comm) Register(ctx context.Context) (string, error) {
	info := getOSInfo()
	c.mu.Lock()
	if c.cfg.AgentID == "" {
		c.cfg.AgentID = generateAgentID()
		if err := saveAgentID(&c.cfg, c.cfg.AgentID); err != nil {
			c.logger.Printf("保存 agent_id 失败: %v", err)
		}
	}
	agentID := c.cfg.AgentID
	c.mu.Unlock()
	payload, _ := json.Marshal(map[string]any{
		"agentId":      agentID,
		"hostname":     info.Hostname,
		"osType":       info.OsType,
		"osVersion":    info.OsVersion,
		"cpuArch":      info.Arch,
		"agentVersion": AgentVersion,
	})
	status, data, err := c.doJSONWith(ctx, http.MethodPost, "/api/v1/auth/agent/register", nil, payload, 0, false, true)
	if err != nil {
		return "", err
	}
	if status == http.StatusUnauthorized || status == http.StatusForbidden {
		return "", fmt.Errorf("注册被拒绝（HTTP %d）：注册凭证无效或缺失，"+
			"请核对 agent.enroll_secret 与服务端 XDR_ENROLL_SECRET 是否一致", status)
	}
	if status == http.StatusServiceUnavailable {
		return "", fmt.Errorf("注册被拒绝（HTTP 503）：服务端未配置注册密钥，" +
			"请让运维设置 XDR_ENROLL_SECRET 后重启 auth-service")
	}
	if status >= 400 {
		return "", fmt.Errorf("注册返回 HTTP %d: %s", status, truncate(string(data), 300))
	}
	var env apiEnvelope
	if err := json.Unmarshal(data, &env); err != nil {
		return "", fmt.Errorf("注册响应非法 JSON: %w", err)
	}
	var result struct {
		Token   string `json:"token"`
		AgentID string `json:"agentId"`
	}
	if err := json.Unmarshal(env.Data, &result); err != nil || result.Token == "" {
		return "", fmt.Errorf("注册响应缺少 token: %s", truncate(string(data), 300))
	}
	c.mu.Lock()
	if result.AgentID != "" && result.AgentID != c.cfg.AgentID {
		if err := saveAgentID(&c.cfg, result.AgentID); err != nil {
			c.logger.Printf("保存服务端分配 agent_id 失败: %v", err)
		}
	}
	c.token = result.Token
	c.mu.Unlock()
	if err := writeToken(c.cfg, result.Token); err != nil {
		c.logger.Printf("保存令牌失败: %v", err)
	}
	c.logger.Printf("Agent 注册成功: %s", c.GetAgentID())
	return result.Token, nil
}

func (c *Comm) tryRegister(ctx context.Context) bool {
	c.regMu.Lock()
	defer c.regMu.Unlock()
	if time.Since(c.lastReg) < 60*time.Second {
		return false
	}
	c.lastReg = time.Now()
	c.logger.Printf("令牌失效（401），尝试重新注册")
	_, err := c.Register(ctx)
	return err == nil
}

func (c *Comm) postRaw(ctx context.Context, endpoint string, payload []byte) (int, []byte, error) {
	status, data, err := c.request(ctx, http.MethodPost, endpoint, nil, payload)
	if err != nil {
		return 0, nil, err
	}
	if status >= 400 {
		return status, data, fmt.Errorf("HTTP %d: %s", status, truncate(string(data), 300))
	}
	return status, data, nil
}

// postWithRetry 发送并重试；cacheOnFailure=true 时失败入本地补传队列。
// 4xx（除 408/429）表示请求本身非法，不重试也不入队，避免坏数据反复重放。
func (c *Comm) postWithRetry(ctx context.Context, endpoint string, payload []byte, cacheOnFailure bool) error {
	var lastErr error
	attempts := c.cfg.RetryTimes + 1
	if attempts < 1 {
		attempts = 1
	}
	for attempt := 1; attempt <= attempts; attempt++ {
		status, data, err := c.request(ctx, http.MethodPost, endpoint, nil, payload)
		if err == nil {
			if status >= 400 && status < 500 && status != 408 && status != 429 {
				// 不重试是对的：4xx 是请求本身的问题（令牌被拒、参数非法），
				// 原样重发只会得到同样的结果，还会把坏数据刷进服务端日志。
				//
				// 但**必须返回错误**，不能 return nil。这里曾经 return nil，
				// 含义变成"发送成功"，于是：
				//   - maybeReportUserInfo 把 userInfoSent 置 true，403 之后再没重试过，
				//     终端登记信息永久丢失（线上就是这么坏了几天的，日志还写着"已上报"）；
				//   - SendHeartbeat 把 403 当心跳成功，终端"看起来在线"但服务端没记录。
				// 4xx 造成的后果是不重试，而不是成功——两者必须分开表达。
				c.logger.Printf("发送被拒绝 %s: HTTP %d（请求被拒，不重试）", endpoint, status)
				return fmt.Errorf("HTTP %d: %s", status, truncate(string(data), 200))
			}
			if status < 400 {
				return nil
			}
			err = fmt.Errorf("HTTP %d: %s", status, truncate(string(data), 200))
		}
		lastErr = err
		if attempt <= c.cfg.RetryTimes && c.cfg.RetryDelay > 0 {
			c.logger.Printf("发送失败 %s（第 %d 次），%ds 后重试: %v", endpoint, attempt, c.cfg.RetryDelay, err)
			select {
			case <-ctx.Done():
				return ctx.Err()
			case <-time.After(time.Duration(c.cfg.RetryDelay) * time.Second):
			}
		}
	}
	if cacheOnFailure {
		if qerr := c.queue.Enqueue(endpoint, payload); qerr != nil {
			c.logger.Printf("事件缓存失败，本条 %s 丢失: %v", endpoint, qerr)
		} else {
			c.logger.Printf("发送失败 %s，已缓存本地等待补传: %v", endpoint, lastErr)
		}
	}
	return lastErr
}

func (c *Comm) SendEvent(ctx context.Context, eventType string, eventData any, priority string) {
	if priority == "" {
		priority = "LOW"
	}
	body, err := json.Marshal(map[string]any{
		"agentId":   c.GetAgentID(),
		"eventType": eventType,
		"eventData": eventData,
		"priority":  priority,
	})
	if err != nil {
		c.logger.Printf("序列化事件失败 %s: %v", eventType, err)
		return
	}
	_ = c.postWithRetry(ctx, "/api/v1/events", body, true)
}

func (c *Comm) SendHeartbeat(ctx context.Context, extra map[string]any) bool {
	info := getOSInfo()
	ip, mac := primaryIPAndMAC()
	data := map[string]any{
		"agentId":      c.GetAgentID(),
		"hostname":     info.Hostname,
		"osType":       info.OsType,
		"osVersion":    info.OsVersion,
		"osPrettyName": info.OsPrettyName,
		"kernel":       info.Kernel,
		"cpuArch":      info.Arch,
		"memoryTotal":  memTotalBytes(),
		"ipAddress":    ip,
		"macAddress":   mac,
		"agentVersion": AgentVersion,
	}
	for k, v := range extra {
		data[k] = v
	}
	body, _ := json.Marshal(data)
	// 心跳不缓存，不重试太多次；失败下个周期会再来
	return c.postWithRetry(ctx, "/api/v1/heartbeat", body, false) == nil
}

func (c *Comm) FlushQueue(ctx context.Context) {
	sent, remaining, err := c.queue.Drain(100, func(endpoint string, payload []byte) bool {
		st, _, e := c.doJSON(ctx, http.MethodPost, endpoint, nil, payload, 0, true)
		if e != nil {
			return false
		}
		if st == http.StatusUnauthorized {
			// 令牌过期：先尝试重注册，成功后再发一次
			if c.tryRegister(ctx) {
				st2, _, e2 := c.doJSON(ctx, http.MethodPost, endpoint, nil, payload, 0, true)
				return e2 == nil && st2 < 400
			}
			return false
		}
		// 4xx（除 408/429）等坏数据补传也没用，丢弃该条继续后面的
		if st >= 400 && st < 500 && st != 408 && st != 429 {
			return true
		}
		return st < 400
	})
	if err != nil {
		c.logger.Printf("补传队列失败: %v", err)
	} else if sent > 0 {
		c.logger.Printf("补传缓存事件 %d 条，剩余 %d 条", sent, remaining)
	}
}

type PendingCommand struct {
	ID          any             `json:"id"`
	CommandType string          `json:"commandType"`
	CommandData json.RawMessage `json:"commandData"`
}

func (c *Comm) GetPendingCommands(ctx context.Context) []PendingCommand {
	endpoint := fmt.Sprintf("/api/v1/policies/commands/pending/%s", url.PathEscape(c.GetAgentID()))
	st, data, err := c.request(ctx, http.MethodGet, endpoint, nil, nil)
	if err != nil || st >= 400 {
		if err != nil {
			c.logger.Printf("拉取待执行指令失败: %v", err)
		}
		return nil
	}
	var env struct {
		Code int               `json:"code"`
		Data []PendingCommand  `json:"data"`
	}
	if err := json.Unmarshal(data, &env); err != nil || len(env.Data) == 0 {
		return nil
	}
	return env.Data
}

func (c *Comm) UpdateCommandStatus(ctx context.Context, id any, status string, errMsg string) {
	endpoint := fmt.Sprintf("/api/v1/policies/commands/%s/status", url.PathEscape(fmt.Sprint(id)))
	q := url.Values{}
	q.Set("status", status)
	if errMsg != "" {
		q.Set("error", errMsg)
	}
	_, _, err := c.request(ctx, http.MethodPut, endpoint, q, nil)
	if err != nil {
		c.logger.Printf("反馈指令状态失败: %v", err)
	}
}

func (c *Comm) GetEffectivePolicy(ctx context.Context) (version any, content map[string]any, err error) {
	endpoint := fmt.Sprintf("/api/v1/policies/effective/%s", url.PathEscape(c.GetAgentID()))
	st, data, e := c.request(ctx, http.MethodGet, endpoint, nil, nil)
	if e != nil {
		return nil, nil, e
	}
	if st >= 400 {
		return nil, nil, fmt.Errorf("HTTP %d", st)
	}
	var env apiEnvelope
	if e := json.Unmarshal(data, &env); e != nil {
		return nil, nil, e
	}
	if len(env.Data) == 0 || string(env.Data) == "null" {
		return nil, nil, nil
	}
	var policy struct {
		Version any    `json:"version"`
		Content any    `json:"content"`
	}
	if e := json.Unmarshal(env.Data, &policy); e != nil {
		return nil, nil, e
	}
	switch v := policy.Content.(type) {
	case string:
		if strings.TrimSpace(v) == "" {
			return policy.Version, map[string]any{}, nil
		}
		if e := json.Unmarshal([]byte(v), &content); e != nil {
			return policy.Version, nil, e
		}
	case map[string]any:
		content = v
	default:
		content = map[string]any{}
	}
	return policy.Version, content, nil
}

func (c *Comm) PostJSON(ctx context.Context, endpoint string, payload any, cacheOnFailure bool) error {
	body, err := json.Marshal(payload)
	if err != nil {
		return err
	}
	return c.postWithRetry(ctx, endpoint, body, cacheOnFailure)
}

func (c *Comm) GetJSON(ctx context.Context, endpoint string) ([]byte, error) {
	st, data, err := c.request(ctx, http.MethodGet, endpoint, nil, nil)
	if err != nil {
		return nil, err
	}
	if st >= 400 {
		return nil, errors.New("HTTP " + http.StatusText(st))
	}
	return data, nil
}

func truncate(s string, n int) string {
	r := []rune(s)
	if len(r) <= n {
		return s
	}
	return string(r[:n]) + "..."
}
