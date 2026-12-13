package com.xdr.insight.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xdr.common.dto.PageResponse;
import com.xdr.common.exception.BusinessException;
import com.xdr.insight.core.AgenticEngine;
import com.xdr.insight.core.AnswerEngine;
import com.xdr.insight.core.Bound;
import com.xdr.insight.core.Catalog;
import com.xdr.insight.dto.AskRequest;
import com.xdr.insight.dto.InsightAnswer;
import com.xdr.insight.dto.MessageView;
import com.xdr.insight.dto.SessionCreateRequest;
import com.xdr.insight.dto.SessionUpdateRequest;
import com.xdr.insight.mapper.ChatMessageMapper;
import com.xdr.insight.mapper.ChatSessionMapper;
import com.xdr.insight.mapper.SkillPrefMapper;
import com.xdr.insight.model.ChatMessage;
import com.xdr.insight.model.ChatSession;
import com.xdr.insight.model.SkillPref;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话服务：会话归属、消息落库、回答生成。
 * 所有入口都带 userId 做归属校验 —— 会话仅本人可见（设计文档 11.5），
 * 共享只走"生成报告"这条显式动作，不在会话层开口子。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatSessionService {

    private final ChatSessionMapper sessionMapper;
    private final ChatMessageMapper messageMapper;
    private final SkillPrefMapper skillPrefMapper;
    private final AnswerEngine answerEngine;
    private final AgenticEngine agenticEngine;
    private final ObjectMapper objectMapper;

    @Value("${xdr.insight.session-retention-days:30}")
    private int retentionDays;

    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    // ==================== 会话 ====================

    @Transactional
    public ChatSession create(String userId, SessionCreateRequest req) {
        ChatSession s = new ChatSession();
        s.setUserId(userId);
        String role = req.getAgentRole();
        s.setAgentRole(Catalog.hasRole(role) ? role : "threat");
        String title = req.getTitle();
        s.setTitle(title == null || title.isBlank() ? "新会话" : title.trim());
        s.setBoundType(req.getBoundType());
        s.setBoundId(req.getBoundId());
        s.setBoundLabel(req.getBoundLabel());
        s.setMessageCount(0);
        s.setLastActiveAt(LocalDateTime.now());
        sessionMapper.insert(s);
        return s;
    }

    public PageResponse<ChatSession> list(String userId, String keyword, String role, int page, int size) {
        LambdaQueryWrapper<ChatSession> q = new LambdaQueryWrapper<ChatSession>()
                .eq(ChatSession::getUserId, userId)
                .orderByDesc(ChatSession::getLastActiveAt);
        if (keyword != null && !keyword.isBlank()) {
            q.like(ChatSession::getTitle, keyword.trim());
        }
        if (role != null && !role.isBlank()) {
            q.eq(ChatSession::getAgentRole, role);
        }
        Page<ChatSession> p = sessionMapper.selectPage(new Page<>(Math.max(1, page), Math.min(100, size)), q);
        return PageResponse.of(p.getRecords(), p.getTotal(), p.getCurrent(), p.getSize());
    }

    /** 会话详情：会话本身 + 全部消息（按时间正序，前端直接渲染） */
    public Map<String, Object> detail(String userId, String sessionId) {
        ChatSession s = requireOwned(userId, sessionId);
        List<ChatMessage> msgs = messageMapper.selectList(
                new LambdaQueryWrapper<ChatMessage>()
                        .eq(ChatMessage::getSessionId, sessionId)
                        .orderByAsc(ChatMessage::getCreatedAt)
                        .orderByDesc(ChatMessage::getRole));

        List<MessageView> views = new ArrayList<>();
        for (ChatMessage m : msgs) {
            views.add(toView(m));
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("session", s);
        resp.put("messages", views);
        return resp;
    }

    @Transactional
    public ChatSession update(String userId, String sessionId, SessionUpdateRequest req) {
        ChatSession s = requireOwned(userId, sessionId);
        if (req.getTitle() != null && !req.getTitle().isBlank()) {
            s.setTitle(req.getTitle().trim());
        }
        if (req.getAgentRole() != null && Catalog.hasRole(req.getAgentRole())) {
            s.setAgentRole(req.getAgentRole());
        }
        if (req.getBoundType() != null) {
            // 解绑必须写空串而不是 null：MyBatis-Plus 的 updateById 默认跳过 null 字段，
            // 传 null 只会改 boundType，boundId 仍留在库里，下次读回来绑定又"复活"。
            boolean clearing = req.getBoundType().isBlank();
            s.setBoundType(clearing ? "" : req.getBoundType());
            s.setBoundId(clearing || req.getBoundId() == null ? "" : req.getBoundId());
            s.setBoundLabel(clearing || req.getBoundLabel() == null ? "" : req.getBoundLabel());
        }
        s.setLastActiveAt(LocalDateTime.now());
        sessionMapper.updateById(s);
        return s;
    }

    /** 逻辑删除（MyBatis-Plus @TableLogic），消息保留在原表，便于审计回溯 */
    @Transactional
    public void delete(String userId, String sessionId) {
        ChatSession s = requireOwned(userId, sessionId);
        sessionMapper.deleteById(s.getId());
    }

    // ==================== 消息 ====================

    /**
     * 提问：先落用户消息，再生成回答并落库。
     * 回答生成失败也要留一条说明性消息，不能让人只看到自己说的话而没有回应。
     */
    @Transactional
    public Map<String, Object> ask(String userId, String sessionId, AskRequest req) {
        if (req.getContent() == null || req.getContent().isBlank()) {
            throw new BusinessException("提问内容不能为空");
        }
        ChatSession s = requireOwned(userId, sessionId);

        String roleId = Catalog.hasRole(req.getRole()) ? req.getRole() : s.getAgentRole();
        Bound bound = new Bound(s.getBoundType(), s.getBoundId(), s.getBoundLabel());
        if (req.getBoundType() != null) {
            bound = new Bound(req.getBoundType(), req.getBoundId(), req.getBoundLabel());
        }

        ChatMessage userMsg = new ChatMessage();
        userMsg.setSessionId(sessionId);
        userMsg.setRole("user");
        userMsg.setContent(req.getContent().trim());
        userMsg.setMode("rule");
        userMsg.setDurationMs(0);
        messageMapper.insert(userMsg);

        // 多轮上下文：只继承上一轮的「意图」，不继承结论 —— 结论必须每轮重新取数，避免复述过期判断
        String lastIntent = lastAssistantIntent(sessionId);

        InsightAnswer answer = null;
        try {
            // agent 模式：模型自己决定取哪些数（工具白名单仍是角色 Skill ∩ 用户开关）。
            // 返回 null 表示"这轮用不了"（模型未配置/超时/没跑通），此时回退规则引擎 ——
            // 用户要么拿到更贴问题的答案，要么拿到原来那个，不会拿到"智能体挂了"。
            String mode = req.getMode() == null ? "auto" : req.getMode().trim().toLowerCase();
            if (!"rule".equals(mode)) {
                answer = agenticEngine.answer(req.getContent().trim(), Catalog.role(roleId), bound,
                        enabledSkillIds(userId), recentContext(sessionId));
            }
            if (answer == null) {
                answer = answerEngine.answer(req.getContent().trim(), Catalog.role(roleId), bound, lastIntent);
                // 用户开了模型却走了规则链路，必须在回答里说清，否则会以为"模型看过这些数据"。
                // 规则引擎自己也会写 llmFallback（措辞改写失败），那种情况不覆盖。
                if (answer != null && answer.getLlmFallback() == null
                        && agenticEngine.available() && !"rule".equals(mode)) {
                    answer.setLlmFallback("模型取数本轮未完成（超时或输出不合格），已回退规则引擎取数；"
                            + "结论与数字仍来自确定性查询");
                }
            }
        } catch (Exception e) {
            log.error("生成回答失败 sessionId={}", sessionId, e);
            answer = new InsightAnswer();
            answer.setAgentRole(roleId);
            answer.setIntent("UNKNOWN");
            answer.setMode("rule");
            answer.setConfidence(0);
            answer.setConclusion("回答生成失败");
            answer.setBody("本轮查询在执行中出错：" + e.getMessage()
                    + "\n\n这不是「没有问题」，而是**没有查成**。请稍后重试，或直接到对应页面确认。");
        }

        ChatMessage aiMsg = new ChatMessage();
        aiMsg.setSessionId(sessionId);
        aiMsg.setRole("assistant");
        aiMsg.setAgentRole(roleId);
        aiMsg.setContent(answer.getConclusion());
        aiMsg.setAnswer(answer.getBody());
        aiMsg.setIntent(answer.getIntent());
        aiMsg.setMode(answer.getMode());
        aiMsg.setDurationMs((int) answer.getDurationMs());
        aiMsg.setPayload(writePayload(answer));
        messageMapper.insert(aiMsg);

        // 会话状态：首问自动补标题、切角色、刷新活跃时间
        s.setMessageCount((s.getMessageCount() == null ? 0 : s.getMessageCount()) + 2);
        s.setLastActiveAt(LocalDateTime.now());
        s.setAgentRole(roleId);
        if ("新会话".equals(s.getTitle())) {
            String t = req.getContent().trim().replaceAll("\\s+", " ");
            s.setTitle(t.length() > 30 ? t.substring(0, 30) + "…" : t);
        }
        sessionMapper.updateById(s);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("session", s);
        resp.put("userMessage", toView(userMsg));
        resp.put("message", toView(aiMsg));
        return resp;
    }

    public List<MessageView> messages(String userId, String sessionId) {
        requireOwned(userId, sessionId);
        List<ChatMessage> msgs = messageMapper.selectList(
                new LambdaQueryWrapper<ChatMessage>()
                        .eq(ChatMessage::getSessionId, sessionId)
                        .orderByAsc(ChatMessage::getCreatedAt)
                        .orderByDesc(ChatMessage::getRole));
        List<MessageView> views = new ArrayList<>();
        for (ChatMessage m : msgs) {
            views.add(toView(m));
        }
        return views;
    }

    // ==================== Skill 启停 ====================

    public List<Map<String, Object>> skills(String userId) {
        List<SkillPref> prefs = skillPrefMapper.selectList(
                new LambdaQueryWrapper<SkillPref>().eq(SkillPref::getUserId, userId));
        Map<String, Boolean> prefMap = new LinkedHashMap<>();
        for (SkillPref p : prefs) {
            prefMap.put(p.getSkillId(), p.getEnabled() != null && p.getEnabled() == 1);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (var sk : Catalog.skills()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", sk.getId());
            m.put("name", sk.getName());
            m.put("desc", sk.getDesc());
            m.put("permission", sk.getPermission());
            m.put("dataSource", sk.getDataSource());
            m.put("queryRef", sk.getQueryRef());
            m.put("enabled", prefMap.getOrDefault(sk.getId(), sk.isDefaultEnabled()));
            out.add(m);
        }
        return out;
    }

    @Transactional
    public void toggleSkill(String userId, String skillId, boolean enabled) {
        if (Catalog.skill(skillId) == null) {
            throw new BusinessException("未知 Skill: " + skillId);
        }
        SkillPref pref = skillPrefMapper.selectOne(new LambdaQueryWrapper<SkillPref>()
                .eq(SkillPref::getUserId, userId)
                .eq(SkillPref::getSkillId, skillId)
                .last("LIMIT 1"));
        if (pref == null) {
            pref = new SkillPref();
            pref.setUserId(userId);
            pref.setSkillId(skillId);
            pref.setEnabled(enabled ? 1 : 0);
            skillPrefMapper.insert(pref);
        } else {
            pref.setEnabled(enabled ? 1 : 0);
            skillPrefMapper.updateById(pref);
        }
    }

    // ==================== 过期清理 ====================

    /** 每天 03:20 清理超过保留期的会话（设计文档 11.5：保留 30 天） */
    @Scheduled(cron = "0 20 3 * * ?")
    public void purgeExpired() {
        LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
        int n = sessionMapper.delete(new LambdaQueryWrapper<ChatSession>()
                .lt(ChatSession::getLastActiveAt, cutoff));
        if (n > 0) {
            log.info("清理过期会话 {} 个（早于 {}）", n, cutoff);
        }
    }

    // ==================== 内部 ====================

    private ChatSession requireOwned(String userId, String sessionId) {
        ChatSession s = sessionMapper.selectById(sessionId);
        if (s == null) {
            throw new BusinessException("会话不存在或已删除");
        }
        if (userId == null || !userId.equals(s.getUserId())) {
            throw new BusinessException("会话不属于当前用户");
        }
        return s;
    }

    private String writePayload(InsightAnswer a) {
        try {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("confidence", a.getConfidence());
            p.put("intent", a.getIntent());
            p.put("mode", a.getMode());
            p.put("perspective", a.getPerspective());
            p.put("evidence", a.getEvidence());
            p.put("actions", a.getActions());
            p.put("steps", a.getSteps());
            p.put("followUps", a.getFollowUps());
            p.put("llmModel", a.getLlmModel());
            p.put("llmFallback", a.getLlmFallback());
            return objectMapper.writeValueAsString(p);
        } catch (Exception e) {
            log.warn("序列化回答载荷失败", e);
            return null;
        }
    }

    /** 上一轮回答的意图：只在没命中关键词的追问句上生效，见 Intent#detect(String, String) */
    /** 用户启用的 Skill：无记录按默认启用，显式关掉的不进模型工具集 */
    private List<String> enabledSkillIds(String userId) {
        Map<String, Boolean> pref = new LinkedHashMap<>();
        for (SkillPref p : skillPrefMapper.selectList(
                new LambdaQueryWrapper<SkillPref>().eq(SkillPref::getUserId, userId))) {
            pref.put(p.getSkillId(), p.getEnabled() != null && p.getEnabled() == 1);
        }
        List<String> out = new ArrayList<>();
        for (var sk : Catalog.skills()) {
            Boolean v = pref.get(sk.getId());
            if (v == null ? sk.isDefaultEnabled() : v) {
                out.add(sk.getId());
            }
        }
        return out;
    }

    /**
     * 最近两轮问答的极简上下文。
     * 只带"问过什么、结论是什么"，不带全部取数细节：追问（"它的计划任务呢"）需要知道
     * 上一轮说的是哪台机器，但不需要把上一轮的进程清单再灌一遍。
     */
    private String recentContext(String sessionId) {
        List<ChatMessage> recent = messageMapper.selectList(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .orderByDesc(ChatMessage::getCreatedAt)
                .last("limit 6"));
        if (recent == null || recent.size() <= 1) {
            return "";
        }
        List<ChatMessage> ordered = new ArrayList<>(recent);
        java.util.Collections.reverse(ordered);
        // 最后一条是本轮刚插入的提问，不能进"上文"，否则问题会出现两遍
        if (!ordered.isEmpty()) {
            ordered.remove(ordered.size() - 1);
        }
        StringBuilder sb = new StringBuilder();
        for (ChatMessage m : ordered) {
            String text = m.getContent();
            if (text == null || text.isBlank()) {
                continue;
            }
            sb.append("user".equals(m.getRole()) ? "用户问：" : "上一轮结论：")
                    .append(text.length() > 120 ? text.substring(0, 120) + "…" : text)
                    .append("\n");
        }
        return sb.toString().trim();
    }

    private String lastAssistantIntent(String sessionId) {
        ChatMessage last = messageMapper.selectOne(new LambdaQueryWrapper<ChatMessage>()
                .eq(ChatMessage::getSessionId, sessionId)
                .eq(ChatMessage::getRole, "assistant")
                .orderByDesc(ChatMessage::getCreatedAt)
                .last("LIMIT 1"));
        return last == null ? null : last.getIntent();
    }

    private MessageView toView(ChatMessage m) {
        MessageView v = new MessageView();
        v.setId(m.getId());
        v.setRole(m.getRole());
        v.setAgentRole(m.getAgentRole());
        v.setContent(m.getContent());
        v.setAnswer(m.getAnswer());
        v.setIntent(m.getIntent());
        v.setMode(m.getMode());
        v.setDurationMs(m.getDurationMs());
        v.setCreatedAt(m.getCreatedAt() == null ? null : m.getCreatedAt().format(TIME_FMT));
        if (m.getAgentRole() != null) {
            v.setPerspective(Catalog.role(m.getAgentRole()).getPerspective());
        }
        if (m.getPayload() != null && !m.getPayload().isBlank()) {
            try {
                JsonNode node = objectMapper.readTree(m.getPayload());
                v.setConfidence(node.path("confidence").asInt(0));
                v.setEvidence(toList(node.path("evidence")));
                v.setActions(toList(node.path("actions")));
                v.setSteps(toList(node.path("steps")));
                List<String> fu = new ArrayList<>();
                for (JsonNode n : node.path("followUps")) {
                    if (n.isTextual()) {
                        fu.add(n.asText());
                    }
                }
                v.setFollowUps(fu);
                String model = node.path("llmModel").asText("");
                v.setLlmModel(model.isBlank() ? null : model);
                String fb = node.path("llmFallback").asText("");
                v.setLlmFallback(fb.isBlank() ? null : fb);
            } catch (Exception e) {
                log.warn("解析消息载荷失败 id={}", m.getId());
            }
        }
        return v;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> toList(JsonNode node) {
        if (node == null || !node.isArray()) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode n : node) {
            out.add(objectMapper.convertValue(n, Map.class));
        }
        return out;
    }
}
