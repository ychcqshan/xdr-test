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

    /** 一次工具调用：id 必须原样回传给模型，否则下一轮 messages 会因 tool_call_id 失配被拒 */
    public record ToolCall(String id, String name, String arguments) {
    }

    /**
     * 带工具的调用结果。两种形态：
     * toolCalls 非空 → 模型要取数，本轮不产出结论；content 非空 → 模型认为数据够了，出结论。
     */
    public record LlmReply(boolean ok, String content, List<ToolCall> toolCalls, String finishReason,
            long ms, String error, int httpStatus) {

        public static LlmReply fail(String error, long ms, int status) {
            return new LlmReply(false, null, List.of(), null, ms, error, status);
        }

        public boolean wantsTools() {
            return toolCalls != null && !toolCalls.isEmpty();
        }
    }

    /**
     * 带 function calling 的多轮调用。
     * <p>
     * messages 由调用方维护完整历史（system → user → assistant(tool_calls) → tool 结果 → …），
     * 这里不做任何裁剪或拼装 —— 多轮工具调用一旦丢条或被改写，模型会重复取同样的数。
     */
    public LlmReply chatWithTools(String baseUrl, String apiKey, String model, double temperature,
            int maxTokens, int timeoutMs, List<Map<String, Object>> messages, List<Map<String, Object>> tools) {
        long t0 = System.currentTimeMillis();
        String endpoint;
        try {
            endpoint = endpointOf(baseUrl);
        } catch (Exception e) {
            return LlmReply.fail("接口地址不合法：" + e.getMessage(), 0, 0);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("temperature", temperature);
        body.put("max_tokens", maxTokens);
        body.put("stream", false);
        body.put("messages", messages);
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
            body.put("tool_choice", "auto");
        }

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
            return LlmReply.fail("构造请求失败：" + e.getMessage(), 0, 0);
        }

        HttpResponse<String> resp;
        try {
            resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (java.net.http.HttpTimeoutException e) {
            return LlmReply.fail("取数决策超时（" + timeoutMs + "ms）", System.currentTimeMillis() - t0, 0);
        } catch (ConnectException e) {
            return LlmReply.fail("连接失败：无法访问 " + hostOf(endpoint), System.currentTimeMillis() - t0, 0);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return LlmReply.fail("调用被中断", System.currentTimeMillis() - t0, 0);
        } catch (Exception e) {
            return LlmReply.fail("调用异常：" + e.getClass().getSimpleName(), System.currentTimeMillis() - t0, 0);
        }

        long ms = System.currentTimeMillis() - t0;
        int status = resp.statusCode();
        if (status < 200 || status >= 300) {
            return LlmReply.fail(classify(status, resp.body()), ms, status);
        }

        try {
            JsonNode root = objectMapper.readTree(resp.body() == null ? "" : resp.body());
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                String err = root.path("error").path("message").asText("");
                return LlmReply.fail(err.isBlank() ? "返回结构异常：没有 choices" : "模型返回错误：" + err, ms, status);
            }
            JsonNode choice = choices.get(0);
            JsonNode msg = choice.path("message");
            String content = msg.path("content").asText("");
            if (content.isBlank()) {
                content = msg.path("reasoning_content").asText("");
            }
            List<ToolCall> calls = new ArrayList<>();
            JsonNode tc = msg.path("tool_calls");
            if (tc.isArray()) {
                for (JsonNode one : tc) {
                    String id = one.path("id").asText("");
                    String name = one.path("function").path("name").asText("");
                    String args = one.path("function").path("arguments").asText("{}");
                    if (!name.isBlank()) {
                        calls.add(new ToolCall(id.isBlank() ? "call_" + calls.size() : id, name, args));
                    }
                }
            }
            String finish = choice.path("finish_reason").asText("");
            if (content.isBlank() && calls.isEmpty()) {
                return LlmReply.fail("模型既没有取数也没有给结论", ms, status);
            }
            return new LlmReply(true, content.isBlank() ? null : content, calls, finish, ms, null, status);
        } catch (Exception e) {
            return LlmReply.fail("响应解析失败：" + e.getMessage(), ms, status);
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
