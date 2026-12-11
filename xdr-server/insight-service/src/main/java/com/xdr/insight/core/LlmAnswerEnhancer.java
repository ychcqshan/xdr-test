package com.xdr.insight.core;

import com.xdr.insight.client.LlmClient;
import com.xdr.insight.dto.AnswerStep;
import com.xdr.insight.dto.InsightAnswer;
import com.xdr.insight.model.LlmConfig;
import com.xdr.insight.service.LlmConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 模型改写层（措辞层）。
 * <p>
 * 分工写死在代码里：{@link AnswerEngine} 负责意图、取数、结论、依据、动作 —— 全是确定性代码；
 * 这里只拿已经装配好的「事实底稿」去调用模型，让它把话说得更像人写的，或者补一段研判。
 * <p>
 * 三道守卫保证模型不会把数字说飞：
 * <ol>
 *   <li>数字守卫：改写后出现的数字必须是底稿里已有的（列举序号 1-9 除外）；</li>
 *   <li>结构守卫：底稿里的每个 **小节标题** 必须还在，不许把「关键发现」改没了；</li>
 *   <li>篇幅守卫：长度落在 0.55–2.0 倍之间，太短说明偷工、太长说明在自由发挥。</li>
 * </ol>
 * 任一守卫不过、或调用失败/超时，直接保留规则原文并记一条失败步骤 —— 用户看到的是朴素但正确的回答，
 * 以及"模型这次没成功"的事实，而不是一个查不出原因的漂亮错误。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class LlmAnswerEnhancer {

    private static final Pattern HEADING = Pattern.compile("\\*\\*([^*\\n]{2,24})\\*\\*");
    private static final Pattern NUMBER = Pattern.compile("\\d+(?:\\.\\d+)?");

    private final LlmConfigService configService;
    private final LlmClient client;

    private static final String SYSTEM_PROMPT = """
            你是 XDR 终端安全平台的报告编辑。你只能基于用户给出的「事实底稿」写作，禁止引入任何外部知识。
            铁律：
            1. 不得新增、修改、换算任何数字；底稿里没有的数字一个都不许出现（列举用的 1-9 序号除外）。
            2. 不得改变结论方向。底稿说「未发现失陷迹象」，就不能写成「存在失陷风险」或「疑似失陷」。
            3. 保留底稿中所有 **加粗小节标题**，顺序不变；除任务要求的一节外，不得新增其他标题。
            4. 不得编造主机名、IP、时间、产品能力、法规条款或处置时限。
            5. 只输出 Markdown 正文本身：不要开场白，不要「好的」，不要解释你在做什么，不要用代码块包裹。
            """;

    /** 对已有答案做增强；不满足条件（未启用/配置不全）时静默返回，答案保持规则原文 */
    public void enhance(String question, AgentRole role, Bound bound, InsightAnswer ans) {
        LlmConfig cfg = configService.current();
        if (!configService.usable(cfg)) {
            return;
        }
        String scope = cfg.getScope() == null ? "wording" : cfg.getScope().trim();
        String body = ans.getBody() == null ? "" : ans.getBody();
        if (body.isBlank()) {
            return;
        }

        String userPrompt = buildUserPrompt(question, role, bound, body, scope);
        LlmClient.LlmResult r = client.chat(cfg.getBaseUrl(), cfg.getApiKey(), cfg.getModel(),
                cfg.getTemperature() == null ? 0.3 : cfg.getTemperature().doubleValue(),
                cfg.getMaxTokens() == null ? 900 : cfg.getMaxTokens(),
                cfg.getTimeoutMs() == null ? 15000 : cfg.getTimeoutMs(),
                SYSTEM_PROMPT, userPrompt);

        if (!r.ok()) {
            fallback(ans, cfg, r.error(), r.ms());
            return;
        }

        String text = clean(r.content());
        String verdict = switch (scope) {
            case "analysis" -> guardAnalysis(text, body);
            case "full" -> guardRewrite(text, body, true);
            default -> guardRewrite(text, body, false);
        };
        if (verdict != null) {
            fallback(ans, cfg, verdict, r.ms());
            return;
        }

        if ("analysis".equals(scope)) {
            ans.setBody(body + "\n\n" + ensureHeading(text));
        } else {
            ans.setBody(text);
        }
        ans.setMode("hybrid");
        ans.setLlmModel(cfg.getModel());
        ans.setLlmMs(r.ms());
        ans.getSteps().add(new AnswerStep(ans.getSteps().size() + 1,
                "模型措辞（" + cfg.getModel() + "）", "llm/chat/completions", "ok", 0, r.ms()));
    }

    // ==================== 提示词 ====================

    private String buildUserPrompt(String question, AgentRole role, Bound bound, String body, String scope) {
        StringBuilder p = new StringBuilder();
        p.append("【读者视角】").append(role.isManage()
                ? "管理视角（领导 / 安全负责人：只关心风险升降、影响面、要拍什么板）"
                : "运营视角（值班与运维：关心现象、怎么复核、按什么顺序动手）").append("\n");
        p.append("【当前角色】").append(role.getName()).append("｜").append(role.getScope()).append("\n");
        if (bound != null && bound.present()) {
            p.append("【本轮绑定对象】").append(bound.display()).append("\n");
        }
        p.append("【用户问题】").append(question == null ? "" : question.trim()).append("\n\n");
        p.append("【事实底稿】\n").append(body).append("\n\n");
        p.append("【本次任务】\n");
        switch (scope) {
            case "analysis" -> p.append("不要改写底稿。只输出一节「**模型研判**」，3 条以内，"
                    + "说明风险归因、优先级与下一步建议；只能引用底稿已有的事实与数字。");
            case "full" -> p.append("改写底稿（句子更短、先说结论后说依据、去掉重复），"
                    + "并在正文最后新增一节「**模型研判**」，用 3 条以内给出归因与优先动作，"
                    + "只能引用底稿已有的事实与数字。");
            default -> p.append("改写底稿：句子更短、先说结论后说依据、去掉重复表述。"
                    + "保留原有全部 **小节标题** 与全部数字，不新增小节。");
        }
        return p.toString();
    }

    // ==================== 守卫 ====================

    /** 改写类守卫：结构 + 数字 + 篇幅；通过返回 null，否则返回可读原因 */
    private String guardRewrite(String text, String body, boolean requireAnalysis) {
        if (text == null || text.isBlank()) {
            return "模型返回空内容";
        }
        if (text.length() < body.length() * 0.55) {
            return "模型输出过短（" + text.length() + " 字），疑似漏掉了依据，已保留规则原文";
        }
        if (text.length() > Math.max(4000, body.length() * 2)) {
            return "模型输出过长，疑似自由发挥，已保留规则原文";
        }
        for (String h : headings(body)) {
            if (!text.contains(h)) {
                return "模型改写后丢了小节「" + h + "」，已保留规则原文";
            }
        }
        if (requireAnalysis && !text.contains("模型研判")) {
            return "模型未按要求给出「模型研判」小节，已保留规则原文";
        }
        String num = inventedNumber(text, body);
        if (num != null) {
            return "模型输出出现底稿没有的数字「" + num + "」，已保留规则原文";
        }
        return null;
    }

    /** 研判类守卫：只要一段，不许编数字 */
    private String guardAnalysis(String text, String body) {
        if (text == null || text.isBlank()) {
            return "模型返回空内容";
        }
        if (text.length() < 30) {
            return "模型研判过短，已跳过";
        }
        if (text.length() > 2000) {
            return "模型研判过长，已跳过";
        }
        String num = inventedNumber(text, body);
        if (num != null) {
            return "模型研判出现底稿没有的数字「" + num + "」，已跳过";
        }
        return null;
    }

    private Set<String> headings(String body) {
        Set<String> out = new LinkedHashSet<>();
        Matcher m = HEADING.matcher(body == null ? "" : body);
        while (m.find()) {
            String t = m.group(1).trim();
            // 「模型研判」是模型自己要新增的，若底稿里已有则不作为必留项
            if (!t.isBlank() && !"模型研判".equals(t)) {
                out.add(t);
            }
        }
        return out;
    }

    /** 找出改写文本里出现、但底稿中没有的数字（列举序号 1-9 放行） */
    private String inventedNumber(String text, String allowedSource) {
        Set<String> allowed = new LinkedHashSet<>();
        Matcher am = NUMBER.matcher(allowedSource == null ? "" : allowedSource);
        while (am.find()) {
            allowed.add(normalize(am.group()));
        }
        Matcher m = NUMBER.matcher(text);
        while (m.find()) {
            String n = normalize(m.group());
            if (allowed.contains(n)) {
                continue;
            }
            if (n.length() == 1 && "123456789".contains(n)) {
                continue;
            }
            return n;
        }
        return null;
    }

    private String normalize(String n) {
        if (n.contains(".")) {
            String t = n.replaceAll("0+$", "");
            return t.endsWith(".") ? t.substring(0, t.length() - 1) : t;
        }
        return n.replaceFirst("^0+(?=\\d)", "");
    }

    // ==================== 工具 ====================

    private String clean(String s) {
        String t = s == null ? "" : s.trim();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            if (nl > 0) {
                t = t.substring(nl + 1);
            }
            if (t.endsWith("```")) {
                t = t.substring(0, t.length() - 3);
            }
            t = t.trim();
        }
        // 去掉模型习惯性加的开场白（只处理首行，避免误删正文）
        String[] lines = t.split("\n", 2);
        if (lines.length == 2 && lines[0].length() < 40
                && (lines[0].startsWith("好的") || lines[0].startsWith("以下是") || lines[0].startsWith("这是"))) {
            t = lines[1].trim();
        }
        return t;
    }

    private String ensureHeading(String text) {
        String t = text.trim();
        return t.startsWith("模型研判") || t.startsWith("**模型研判**") ? t : "**模型研判**\n" + t;
    }

    private void fallback(InsightAnswer ans, LlmConfig cfg, String reason, long ms) {
        log.warn("模型改写未生效，保留规则原文：{}", reason);
        ans.setLlmFallback(reason);
        ans.setLlmModel(cfg.getModel());
        ans.setLlmMs(ms);
        ans.getSteps().add(new AnswerStep(ans.getSteps().size() + 1,
                "模型措辞未生效（已回退规则原文）", "llm/chat/completions", "failed", 0, ms));
    }
}
