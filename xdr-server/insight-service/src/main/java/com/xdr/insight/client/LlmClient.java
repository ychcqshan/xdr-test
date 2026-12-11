package com.xdr.insight.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 大模型调用客户端：只认 OpenAI 兼容协议（/chat/completions）。
 * <p>
 * 国内主流模型（DeepSeek、通义、智谱、Kimi、Ollama）都兼容这套协议，
 * 所以这里不按厂商写分支，只维护一个"地址归一化"规则：
 * 用户填根地址（https://api.deepseek.com）、带版本（.../v1）或完整端点，都能拼对。
 * <p>
 * 用 JDK 自带 HttpClient 而不是项目里的 RestTemplate：后者的读超时是全局固定的 5s，
 * 模型首字延迟经常超过 5s，会把本来能成的调用直接判死。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class LlmClient {

    private final ObjectMapper objectMapper;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** 单次调用结果：ok=false 时 error 是可以直接给运维看的分类原因，不含密钥 */
    public record LlmResult(boolean ok, String content, long ms, String error, int httpStatus) {
        public static LlmResult ok(String content, long ms, int status) {
            return new LlmResult(true, content, ms, null, status);
        }

        public static LlmResult fail(String error, long ms, int status) {
            return new LlmResult(false, null, ms, error, status);
        }
    }

    public LlmResult chat(String baseUrl, String apiKey, String model, double temperature,
            int maxTokens, int timeoutMs, String systemPrompt, String userPrompt) {
        long t0 = System.currentTimeMillis();
        String endpoint;
        try {
            endpoint = endpointOf(baseUrl);
        } catch (Exception e) {
            return LlmResult.fail("接口地址不合法：" + e.getMessage(), 0, 0);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", temperature);
        body.put("max_tokens", maxTokens);
        body.put("stream", false);
        List<Map<String, String>> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        messages.add(Map.of("role", "user", "content", userPrompt));
        body.put("messages", messages);

        HttpRequest req;
        try {
            req = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofMillis(Math.max(3000, timeoutMs)))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + (apiKey == null ? "" : apiKey.trim()))
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
        } catch (Exception e) {
            return LlmResult.fail("构造请求失败：" + e.getMessage(), 0, 0);
        }

        HttpResponse<String> resp;
        try {
            resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            long ms = System.currentTimeMillis() - t0;
            return LlmResult.fail("调用超时（" + timeoutMs + "ms），已回退规则回答", ms, 0);
        } catch (ConnectException e) {
            long ms = System.currentTimeMillis() - t0;
            return LlmResult.fail("连接失败：无法访问 " + hostOf(endpoint) + "（检查地址与网络出口）", ms, 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            long ms = System.currentTimeMillis() - t0;
            return LlmResult.fail("调用被中断", ms, 0);
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            return LlmResult.fail("调用异常：" + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " " + e.getMessage()), ms, 0);
        }

        long ms = System.currentTimeMillis() - t0;
        int status = resp.statusCode();
        String text = resp.body() == null ? "" : resp.body();

        if (status < 200 || status >= 300) {
            return LlmResult.fail(classify(status, text), ms, status);
        }

        try {
            JsonNode root = objectMapper.readTree(text);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                String err = root.path("error").path("message").asText("");
                return LlmResult.fail(err.isBlank() ? "返回结构异常：没有 choices" : "模型返回错误：" + err, ms, status);
            }
            JsonNode msg = choices.get(0).path("message");
            String content = msg.path("content").asText("");
            if (content.isBlank()) {
                // 部分推理模型把正文放在 reasoning_content，正文为空时兜底取它，避免"调通了却没有内容"
                content = msg.path("reasoning_content").asText("");
            }
            if (content.isBlank()) {
                return LlmResult.fail("模型返回空内容", ms, status);
            }
            return LlmResult.ok(content, ms, status);
        } catch (Exception e) {
            return LlmResult.fail("响应解析失败：" + e.getMessage(), ms, status);
        }
    }

    /** 连通性测试：短 prompt、短超时，只要能拿到一句话就算通 */
    public LlmResult ping(String baseUrl, String apiKey, String model, int timeoutMs) {
        return chat(baseUrl, apiKey, model, 0.0, 16, Math.min(timeoutMs, 10000),
                "你是连通性测试助手。", "只回复两个字：正常");
    }

    /**
     * 地址归一化：
     * 完整端点原样用；以 /v1、/v1beta、/compatible-mode/v1 结尾补 /chat/completions；
     * 只给域名则补 /v1/chat/completions（DeepSeek、Moonshot 等两种写法都通）。
     */
    public static String endpointOf(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw new IllegalArgumentException("地址为空");
        }
        String u = baseUrl.trim();
        while (u.endsWith("/")) {
            u = u.substring(0, u.length() - 1);
        }
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            throw new IllegalArgumentException("需以 http:// 或 https:// 开头");
        }
        if (u.endsWith("/chat/completions")) {
            return u;
        }
        if (u.matches(".*/v\\d+[a-z]*$")) {
            return u + "/chat/completions";
        }
        return u + "/v1/chat/completions";
    }

    private String classify(int status, String body) {
        String detail = "";
        try {
            JsonNode root = objectMapper.readTree(body == null ? "" : body);
            detail = root.path("error").path("message").asText("");
            if (detail.isBlank()) {
                detail = root.path("message").asText("");
            }
        } catch (Exception ignored) {
            // 返回不是 JSON（网关错误页等），只报状态码
        }
        if (detail.length() > 200) {
            detail = detail.substring(0, 200) + "…";
        }
        String head = switch (status) {
            case 401, 403 -> "鉴权失败（" + status + "）：API Key 无效或无权访问该模型";
            case 404 -> "接口不存在（404）：确认地址是否需要带 /v1";
            case 429 -> "调用被限流（429）：额度或并发已满";
            case 400 -> "请求被拒（400）：模型名或参数不被支持";
            default -> status >= 500 ? "模型服务异常（" + status + "）" : "调用失败（" + status + "）";
        };
        return detail.isBlank() ? head : head + "｜" + detail;
    }

    private String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (Exception e) {
            return url;
        }
    }
}
