package com.xdr.insight.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.xdr.common.exception.BusinessException;
import com.xdr.insight.client.LlmClient;
import com.xdr.insight.dto.LlmConfigRequest;
import com.xdr.insight.mapper.LlmConfigMapper;
import com.xdr.insight.model.LlmConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 大模型配置服务：读取 / 保存 / 掩码 / 连通测试。
 * <p>
 * 生效优先级只有一条规则，避免"改了没生效"这种最难查的问题：
 * <b>库里有记录就以库为准；库里没有才读环境变量（application.yml 的 xdr.insight.llm.*）</b>。
 * 页面上保存过一次之后，环境变量就不再影响行为。
 * <p>
 * 密钥处理：只在服务端流转。读取接口返回 hasApiKey + 掩码；写入时传空或含 **** 视为"不修改"。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmConfigService {

    public static final String MAIN_ID = "llm-main";
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final String SCOPE_WORDING = "wording";
    private static final String SCOPE_ANALYSIS = "analysis";
    private static final String SCOPE_FULL = "full";

    private final LlmConfigMapper mapper;
    private final LlmClient client;

    @Value("${xdr.insight.llm.enabled:false}")
    private boolean envEnabled;
    @Value("${xdr.insight.llm.base-url:}")
    private String envBaseUrl;
    @Value("${xdr.insight.llm.api-key:}")
    private String envApiKey;
    @Value("${xdr.insight.llm.model:}")
    private String envModel;
    @Value("${xdr.insight.llm.timeout-ms:15000}")
    private int envTimeoutMs;

    /** 当前生效配置：库里那条优先，没有就用环境变量兜底（不落库） */
    public LlmConfig current() {
        LlmConfig row = row();
        if (row != null) {
            return row;
        }
        LlmConfig env = new LlmConfig();
        env.setEnabled(envEnabled ? 1 : 0);
        env.setBaseUrl(envBaseUrl);
        env.setApiKey(envApiKey);
        env.setModel(envModel);
        env.setScope(SCOPE_WORDING);
        env.setTemperature(new BigDecimal("0.30"));
        env.setMaxTokens(900);
        env.setTimeoutMs(envTimeoutMs);
        return env;
    }

    public boolean usable(LlmConfig c) {
        return c != null && c.getEnabled() != null && c.getEnabled() == 1
                && notBlank(c.getBaseUrl()) && notBlank(c.getApiKey()) && notBlank(c.getModel());
    }

    /** 配置页读取：不含密钥明文 */
    public Map<String, Object> view() {
        LlmConfig c = current();
        boolean db = row() != null;
        boolean ready = usable(c);

        Map<String, Object> m = new LinkedHashMap<>();
        boolean complete = notBlank(c.getBaseUrl()) && notBlank(c.getApiKey()) && notBlank(c.getModel());
        m.put("enabled", c.getEnabled() != null && c.getEnabled() == 1);
        // configured 只看三项填没填齐，与开关无关：关闭状态的配置不该被显示成"未配置"
        m.put("configured", complete);
        m.put("ready", ready);
        m.put("baseUrl", nz(c.getBaseUrl()));
        m.put("model", nz(c.getModel()));
        m.put("scope", nz(c.getScope()).isBlank() ? SCOPE_WORDING : c.getScope());
        m.put("temperature", c.getTemperature() == null ? 0.3 : c.getTemperature().doubleValue());
        m.put("maxTokens", c.getMaxTokens() == null ? 900 : c.getMaxTokens());
        m.put("timeoutMs", c.getTimeoutMs() == null ? 15000 : c.getTimeoutMs());
        m.put("hasApiKey", notBlank(c.getApiKey()));
        m.put("apiKeyMasked", mask(c.getApiKey()));
        m.put("endpoint", endpointOfQuiet(c.getBaseUrl()));
        m.put("source", db ? "db" : "env");
        m.put("updatedBy", nz(c.getUpdatedBy()));
        m.put("lastTestAt", c.getLastTestAt() == null ? "" : c.getLastTestAt().format(TIME_FMT));
        m.put("lastTestOk", c.getLastTestOk() != null && c.getLastTestOk() == 1);
        m.put("lastTestMsg", nz(c.getLastTestMsg()));

        List<String> missing = new ArrayList<>();
        if (!notBlank(c.getBaseUrl())) {
            missing.add("接口地址");
        }
        if (!notBlank(c.getApiKey())) {
            missing.add("API Key");
        }
        if (!notBlank(c.getModel())) {
            missing.add("模型名");
        }
        m.put("missing", missing);
        return m;
    }

    /** 问答页用的轻量状态：只决定徽标显示什么，不含任何地址与密钥 */
    public Map<String, Object> status() {
        LlmConfig c = current();
        boolean ready = usable(c);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("enabled", c.getEnabled() != null && c.getEnabled() == 1);
        m.put("ready", ready);
        m.put("mode", ready ? "hybrid" : "rule");
        m.put("model", ready ? nz(c.getModel()) : "");
        m.put("scope", ready ? nz(c.getScope()) : "");
        return m;
    }

    public Map<String, Object> save(LlmConfigRequest req, String user) {
        LlmConfig existing = row();
        LlmConfig target = existing != null ? existing : current();

        if (req.getEnabled() != null) {
            target.setEnabled(req.getEnabled() ? 1 : 0);
        }
        if (req.getBaseUrl() != null && !req.getBaseUrl().isBlank()) {
            target.setBaseUrl(req.getBaseUrl().trim());
        }
        if (req.getModel() != null && !req.getModel().isBlank()) {
            target.setModel(req.getModel().trim());
        }
        if (req.getApiKey() != null && !req.getApiKey().isBlank() && !req.getApiKey().contains("****")) {
            target.setApiKey(req.getApiKey().trim());
        }
        if (req.getScope() != null && !req.getScope().isBlank()) {
            if (!List.of(SCOPE_WORDING, SCOPE_ANALYSIS, SCOPE_FULL).contains(req.getScope())) {
                throw new BusinessException("未知的作用范围：" + req.getScope());
            }
            target.setScope(req.getScope());
        }
        if (req.getTemperature() != null) {
            double t = Math.max(0, Math.min(2, req.getTemperature()));
            target.setTemperature(BigDecimal.valueOf(t).setScale(2, RoundingMode.HALF_UP));
        }
        if (req.getMaxTokens() != null) {
            target.setMaxTokens(Math.max(64, Math.min(4000, req.getMaxTokens())));
        }
        if (req.getTimeoutMs() != null) {
            target.setTimeoutMs(Math.max(3000, Math.min(40000, req.getTimeoutMs())));
        }

        if (target.getEnabled() != null && target.getEnabled() == 1) {
            // 只在校验"启用"时才强制齐全：允许先存地址、稍后填密钥
            validate(target);
        }
        target.setUpdatedBy(user);

        if (existing == null) {
            target.setId(MAIN_ID);
            mapper.insert(target);
        } else {
            mapper.updateById(target);
        }
        log.info("大模型配置已更新 by={} enabled={} model={}", user, target.getEnabled(), target.getModel());
        return view();
    }

    /** 连通测试：允许用未保存的表单直接测，密钥留空则用已存的那份 */
    public Map<String, Object> test(LlmConfigRequest req) {
        LlmConfig stored = current();
        String baseUrl = req != null && notBlank(req.getBaseUrl()) ? req.getBaseUrl().trim() : stored.getBaseUrl();
        String model = req != null && notBlank(req.getModel()) ? req.getModel().trim() : stored.getModel();
        String apiKey = req != null && notBlank(req.getApiKey()) && !req.getApiKey().contains("****")
                ? req.getApiKey().trim()
                : stored.getApiKey();
        int timeout = req != null && req.getTimeoutMs() != null ? req.getTimeoutMs() : 15000;

        LlmConfig probe = new LlmConfig();
        probe.setBaseUrl(baseUrl);
        probe.setModel(model);
        probe.setApiKey(apiKey);
        validate(probe);

        LlmClient.LlmResult r = client.ping(baseUrl, apiKey, model, timeout);

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", r.ok());
        m.put("ms", r.ms());
        m.put("message", r.ok() ? "连通正常" : r.error());
        m.put("reply", r.ok() ? trim(r.content(), 60) : "");
        m.put("endpoint", endpointOfQuiet(baseUrl));
        m.put("model", model);

        LlmConfig row = row();
        if (row != null) {
            row.setLastTestAt(LocalDateTime.now());
            row.setLastTestOk(r.ok() ? 1 : 0);
            row.setLastTestMsg(trim(r.ok() ? "连通正常（" + r.ms() + "ms）" : r.error(), 480));
            mapper.updateById(row);
        }
        return m;
    }

    // ==================== 内部 ====================

    private LlmConfig row() {
        return mapper.selectOne(new LambdaQueryWrapper<LlmConfig>()
                .orderByAsc(LlmConfig::getCreatedAt)
                .last("LIMIT 1"));
    }

    private void validate(LlmConfig c) {
        if (!notBlank(c.getBaseUrl())) {
            throw new BusinessException("请填写接口地址");
        }
        try {
            LlmClient.endpointOf(c.getBaseUrl());
        } catch (Exception e) {
            throw new BusinessException("接口地址不合法：" + e.getMessage());
        }
        if (!notBlank(c.getApiKey())) {
            throw new BusinessException("请填写 API Key");
        }
        if (!notBlank(c.getModel())) {
            throw new BusinessException("请填写模型名");
        }
    }

    private String endpointOfQuiet(String baseUrl) {
        try {
            return LlmClient.endpointOf(baseUrl);
        } catch (Exception e) {
            return "";
        }
    }

    /** 掩码：保留前缀与后四位，中间固定 ****；短密钥整体打码，避免反推 */
    private String mask(String key) {
        if (!notBlank(key)) {
            return "";
        }
        String k = key.trim();
        if (k.length() <= 10) {
            return "****";
        }
        return k.substring(0, 3) + "****" + k.substring(k.length() - 4);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static String trim(String s, int max) {
        if (s == null) {
            return "";
        }
        String t = s.replaceAll("\\s+", " ").trim();
        return t.length() > max ? t.substring(0, max) + "…" : t;
    }
}
