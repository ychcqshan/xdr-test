package main

import (
	"context"
	"encoding/json"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync/atomic"
	"testing"
)

// TestPostWithRetry4xxSemantics 钉住 4xx 的语义：不重试，但**必须报错**。
//
// 这条曾经是线上真实故障：postWithRetry 对 4xx 直接 return nil，
// 于是 maybeReportUserInfo 认为上报成功、把 userInfoSent 置 true，
// 403 之后再也没重试过，终端登记信息永久丢失；日志上却写着"终端登记信息已上报"。
// 心跳同理——被 403 拒了仍标记心跳成功，终端"显示在线"而服务端没有记录。
//
// 断言分三层，缺一层就会留下原来的漏洞：
//  1. 不重试：请求次数必须恰好是 1（4xx 原样重发只会得到同样结果）
//  2. 不入队：cacheOnFailure=true 时也不能把坏数据放进补传队列
//  3. 返回错误：调用方必须能知道失败，否则又会把失败当成功
func TestPostWithRetry4xxSemantics(t *testing.T) {
	cases := []struct {
		name   string
		status int
	}{
		{"403 引用被拒", http.StatusForbidden},
		{"400 参数非法", http.StatusBadRequest},
		{"404 路径不存在", http.StatusNotFound},
	}

	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			var hits int32
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				atomic.AddInt32(&hits, 1)
				w.WriteHeader(tc.status)
				_, _ = io.WriteString(w, `{"code":`+itoa(tc.status)+`,"message":"rejected"}`)
			}))
			defer srv.Close()

			cfg := Config{
				ServerURL:  srv.URL,
				RetryTimes: 3,
				RetryDelay: 1,
			}
			logger := log.New(io.Discard, "", 0)
			c := newComm(cfg, logger)
			c.token = "fake-token"

			body, _ := json.Marshal(map[string]string{"k": "v"})
			err := c.postWithRetry(context.Background(), "/api/v1/assets/AGENT-X/asset-user", body, true)

			if err == nil {
				t.Fatalf("4xx 不能返回 nil：调用方会把失败当成功（历史故障根因）")
			}
			if !strings.Contains(err.Error(), itoa(tc.status)) {
				t.Errorf("错误信息应包含状态码 %d，实际: %v", tc.status, err)
			}
			if got := atomic.LoadInt32(&hits); got != 1 {
				t.Errorf("4xx 不应重试，期望请求 1 次，实际 %d 次", got)
			}
			// 不入队：队列长度必须还是 0
			if c.queue != nil {
				if n := c.queue.Count(); n != 0 {
					t.Errorf("4xx 不应进入补传队列，实际队列长度 %d", n)
				}
			}
		})
	}
}

// TestPostWithRetry2xxNoError 保证正常路径没被上面的改动带坏。
func TestPostWithRetry2xxNoError(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.WriteHeader(http.StatusOK)
		_, _ = io.WriteString(w, `{"code":200}`)
	}))
	defer srv.Close()

	c := newComm(Config{ServerURL: srv.URL, RetryTimes: 1, RetryDelay: 1}, log.New(io.Discard, "", 0))
	c.token = "fake-token"
	body, _ := json.Marshal(map[string]string{"k": "v"})
	if err := c.postWithRetry(context.Background(), "/api/v1/assets/AGENT-X/asset-user", body, false); err != nil {
		t.Fatalf("2xx 不应报错: %v", err)
	}
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	var b []byte
	for n > 0 {
		b = append([]byte{byte('0' + n%10)}, b...)
		n /= 10
	}
	return string(b)
}
