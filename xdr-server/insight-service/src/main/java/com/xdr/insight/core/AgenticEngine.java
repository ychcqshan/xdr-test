package com.xdr.insight.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xdr.insight.client.LlmClient;
import com.xdr.insight.dto.AnswerStep;
import com.xdr.insight.dto.Evidence;
import com.xdr.insight.dto.Hypothesis;
import com.xdr.insight.dto.InsightAction;
import com.xdr.insight.dto.InsightAnswer;
import com.xdr.insight.model.LlmConfig;
import com.xdr.insight.service.LlmConfigService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 自主取数引擎：模型自己决定查什么、查几次，然后基于真实数据出结论。
 * <p>
 * 与 {@link AnswerEngine} 的分工：
 * <ul>
 *   <li>规则引擎 = 关键词命中哪条预置查询，就取那条数据，模板拼正文，模型只改措辞。
 *       好处是稳定可审计，坏处是「问什么」被 7 条查询钉死了 —— 用户问"看一下它的计划任务"，
 *       规则引擎没有对应的预置查询，只能答非所问。</li>
 *   <li>本引擎 = 给模型一张只读工具清单，它按问题自己组合取数。工具仍是白名单、参数仍是枚举，
 *       但「组合方式」不再需要提前穷举。</li>
 * </ul>
 * 失败（模型不可用 / 超时 / 一轮工具都没跑通 / 输出不合契约）时返回 null，
 * 由上层回退规则引擎 —— 用户要么拿到更好的答案，要么拿到原来那个，不会拿到"智能体崩了"。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AgenticEngine {

    private final LlmConfigService configService;
    private final LlmClient client;
    private final ToolRegistry toolRegistry;
    private final ObjectMapper objectMapper;

    /** 最多 3 轮：前两轮取数，第 3 轮不再给工具、强制出结论 */
    private static final int MAX_ROUNDS = 3;
    /** 总预算：超过就带着已有数据出结论，不再追加取数 */
    private static final long MAX_TOTAL_MS = 75_000L;
    /**
     * 单条工具结果回灌上限。
     * <p>
     * 实测：给 4 份 8KB 结果时，模型把预算大量花在推理上，1600 token 只写出 173 字正文就被
     * finish_reason=length 截断（正文断在词中间）。压到 2.5KB 后正文能完整收尾 ——
     * 判断「有没有异常」并不需要 80 条进程全看见，前 20 条足够。
     */
    private static final int MAX_TOOL_CHARS = 2_500;
    /**
     * 取数轮的 token 预算。取数轮只输出 tool_calls（实测 completion 约 110），
     * 给 800 既安全又快；无脑给 3000 只会让它多写推理，白等几秒。
     */
    private static final int TOOL_ROUND_TOKENS = 800;
    /**
     * 收敛轮的 token 预算。这段要写完整三节正文，且推理链也吃同一个预算，
     * 1600 会偶发截断，3000 才有余量（实测正文 450–510 字、completion 450–650）。
     */
    private static final int FINAL_ROUND_TOKENS = 3_000;
    /**
     * 研判链路的温度固定为 0。
     * <p>
     * 不带情绪地讲：这不是"调参"，是正确性要求。取数结果相同、问题相同，
     * 结论就必须相同——否则这个功能在应急场景里不可用，因为没人能在两次相反
     * 答案之间做决定。配置项里的 temperature 只对 scope=wording 的改写场景有意义。
     */
    private static final double TEMPERATURE_DETERMINISTIC = 0.0d;

    private static final Pattern NUM = Pattern.compile("\\d+(?:\\.\\d+)?");
    private static final Pattern ACTION_LINE = Pattern.compile("^\\s*[-*•]\\s*(.+)$");

    /**
     * @return 装配好的回答；返回 null 表示"本轮用不了 agent 模式"，调用方应回退规则引擎
     */
    public InsightAnswer answer(String question, AgentRole role, Bound bound,
            List<String> enabledSkills, String context) {
        LlmConfig cfg = configService.current();
        if (!configService.usable(cfg)) {
            return null;
        }
        List<InsightTool> available = toolRegistry.availableFor(role, enabledSkills);
        if (available.isEmpty()) {
            log.warn("角色 {} 没有可用工具，跳过 agent 模式", role.getId());
            return null;
        }

        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> messages = new ArrayList<>();
        messages.add(msg("system", systemPrompt(role, bound)));
        messages.add(msg("user", userPrompt(question, bound, context)));

        List<Map<String, Object>> specs = new ArrayList<>();
        Set<String> allowedNames = new LinkedHashSet<>();
        for (InsightTool t : available) {
            specs.add(t.toSpec());
            allowedNames.add(t.name());
        }

        InsightAnswer ans = new InsightAnswer();
        ans.setAgentRole(role.getId());
        ans.setPerspective(role.getPerspective());
        ans.setIntent("AGENTIC");
        ans.setMode("agent");

        List<Map<String, Object>> toolTrail = new ArrayList<>();
        Set<String> allowedNumbers = new LinkedHashSet<>();
        // 提问与绑定标签里的数字（IP、agentId 片段、时间）是用户自己给的，不是模型编的：
        // 不先登记就会出现「问 AGENT-85CE…，答完反而提示 85/3753 未溯源」这种噪声。
        collectNumbers(question, allowedNumbers);
        if (bound != null && bound.present()) {
            collectNumbers(bound.display() + " " + bound.id(), allowedNumbers);
        }
        int round = 0;
        int toolCalls = 0;
        int failedTools = 0;
        int emptyTools = 0;
        int okTools = 0;
        boolean sawData = false;
        // 是否真的做过"假设 → 验证"：模型的某个假设被取数结果否定了才算。
        // 这不是形式主义——它区分了"看了一堆数据就下结论"和"提出假设再验证"，
        // 前者是现在被诟病的"弱智感"的主要来源。
        boolean hypothesisTested = false;
        String finalText = null;
        String abortReason = null;
        boolean cutOff = false;
        long llmMs = 0;

        while (round < MAX_ROUNDS) {
            round++;
            if (System.currentTimeMillis() - t0 > MAX_TOTAL_MS) {
                abortReason = "取数预算用尽（" + (MAX_TOTAL_MS / 1000) + "s）";
                break;
            }
            // 最后一轮不再给工具，逼模型用已有数据出结论
            boolean finalRound = round >= MAX_ROUNDS;
            List<Map<String, Object>> roundSpecs = finalRound ? List.of() : specs;
            int tokens = Math.max(cfg.getMaxTokens() == null ? 1600 : cfg.getMaxTokens(),
                    finalRound ? FINAL_ROUND_TOKENS : TOOL_ROUND_TOKENS);
            LlmClient.LlmReply reply = client.chatWithTools(cfg.getBaseUrl(), cfg.getApiKey(),
                    cfg.getModel(),
                    // 研判必须可复现：用 0 而不是配置里的 0.2/0.3。
                    //
                    // 实测证据：同一台机器、同一句"有什么风险"、间隔 1 分钟，
                    // 两次回答的结论从「入侵痕迹持续，高度疑似失陷」变成
                    // 「证据未取到，暂不能定性失陷」。而这两次取到的数据完全一样。
                    // 应急场景里，值班人员问第二遍得到相反答案，就不会再用这个功能。
                    //
                    // 配置里的 temperature 保留给"改写措辞"这类场景（scope=wording），
                    // 研判链路一律不走它：错的答案写得再通顺也没用。
                    TEMPERATURE_DETERMINISTIC,
                    tokens,
                    cfg.getTimeoutMs() == null ? 25_000 : Math.min(cfg.getTimeoutMs(), 35_000),
                    messages, roundSpecs);
            llmMs += reply.ms();

            if (!reply.ok()) {
                abortReason = reply.error();
                break;
            }
            if (!reply.wantsTools()) {
                finalText = reply.content();
                cutOff = "length".equals(reply.finishReason());
                break;
            }
            if (finalRound) {
                // 收敛轮已经不给工具了，模型还想要工具说明它在拖延。
                // 丢弃这次调用（不能把 assistant(tool_calls) 写进 messages —— 没有对应的 tool 响应会 400），
                // 交给循环后的强压总结，别把预算耗在"再查一次"上。
                log.info("收敛轮模型仍请求取数（{} 个），转为强压总结", reply.toolCalls().size());
                break;
            }

            // 把模型的 tool_calls 原样回填，否则下一轮 tool_call_id 对不上直接 400
            messages.add(assistantCallMsg(reply.toolCalls()));
            for (LlmClient.ToolCall call : reply.toolCalls()) {
                toolCalls++;
                // 模型自己选的参数值（如 hours=72）会写进正文，不该算"编造数字"
                collectNumbers(call.arguments(), allowedNumbers);
                QueryResult qr = execute(call, bound, allowedNames);
                log.debug("tool {} args={} -> {} hits={}", call.name(), call.arguments(),
                        qr.getStatus(), qr.getHits());
                if ("failed".equals(qr.getStatus())) {
                    failedTools++;
                } else if ("empty".equals(qr.getStatus()) || qr.getHits() <= 0) {
                    // 空结果单独计数：它既不是成功证据，也不该和"接口挂了"混为一谈。
                    // 两者在置信度里的权重不同（空 = 没查到；失败 = 没查成）。
                    emptyTools++;
                } else {
                    okTools++;
                }
                if (qr.getHits() > 0) {
                    sawData = true;
                }
                String json = toJson(qr);
                collectNumbers(json, allowedNumbers);
                ans.getSteps().add(new AnswerStep(ans.getSteps().size() + 1,
                        "取数：" + titleOf(call.name()) + argHint(call.arguments()),
                        call.name(), qr.getStatus(), qr.getHits(), qr.getCostMs()));
                ans.getEvidence().add(evidenceOf(call, qr));
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("tool", call.name());
                item.put("args", call.arguments());
                item.put("status", qr.getStatus());
                item.put("hits", qr.getHits());
                item.put("summary", qr.getSummary());
                toolTrail.add(item);
                messages.add(toolMsg(call.id(), json));
            }
            if (System.currentTimeMillis() - t0 > MAX_TOTAL_MS) {
                abortReason = "取数预算用尽（" + (MAX_TOTAL_MS / 1000) + "s）";
                break;
            }
        }

        // 轮次用完、模型却始终没给结论：已取到的数据不能白扔，
        // 明确告诉它"没有工具可用了，就用上面的数据回答"，逼出一次正文。
        if ((finalText == null || finalText.isBlank()) && toolCalls > 0) {
            log.info("轮次用尽仍无结论，基于已取 {} 次数据强压总结", toolCalls);
            String forced = forceSummary(cfg, messages);
            if (forced != null && !forced.isBlank()) {
                finalText = forced;
            }
        }
        if (finalText == null || finalText.isBlank()) {
            log.warn("agent 模式未拿到结论，回退规则引擎：rounds={} tools={} reason={}",
                    round, toolCalls, abortReason);
            return null;
        }
        // finish_reason=length：正文会断在半句、多半还缺"建议动作"节。
        // 不做片段拼接（容易重复小节、语义错位），直接让它按更紧的篇幅重写一次；
        // 重写失败就保留残缺正文并在正文里标明，绝不假装完整。
        if (cutOff) {
            log.info("agent 结论被长度截断（{} 字），要求重写一次", finalText.length());
            String retry = rewriteConcise(cfg, messages, finalText);
            if (retry != null && !retry.isBlank()) {
                finalText = retry;
                cutOff = false;
            } else {
                log.warn("重写仍失败，保留被截断的正文");
            }
        }
        if (!sawData && toolCalls > 0) {
            // 工具全跑通但都为空：这本身是个结论（没上报数据），但不该比规则引擎更自信
            log.info("agent 模式取到 0 条数据，轮次={} 工具数={}", round, toolCalls);
        }

        String text = cleanText(finalText);
        String conclusion = section(text, "结论");
        // 结论已经单独进 conclusion 字段（卡片头部会单独展示），正文里再带一遍就是重复。
        // 规则引擎的正文本来就不含结论节，这里对齐，两种模式渲染一致。
        String body = dropSection(text, "结论");
        if (cutOff) {
            body = body + "\n\n> 本次回答触达输出长度上限，正文可能不完整；可把问题拆小（例如只问进程或只问外联）重试。";
        }

        // 数字溯源：允许单个数字（序号）与小型计数，重点抓"编造的大数字"
        List<String> invented = inventedNumbers(text, allowedNumbers);
        if (!invented.isEmpty()) {
            body = body + "\n\n> 数字校验：本轮有 " + invented.size()
                    + " 个数字未能在取数结果中对上（如 " + String.join("、", invented.subList(0,
                            Math.min(3, invented.size()))) + "），请以「依据」里的原始数据为准。";
        }

        ans.setConclusion(conclusion.isBlank() ? firstLine(text) : truncate(conclusion, 80));
        ans.setBody(body);
        ans.setActions(actionsOf(text));
        ans.setFollowUps(followUps(role, bound, toolTrail));

        // 研判结论与假设链：判错成本不对称，所以这里只做"识别"，不做"推断"——
        // 识别不出来就留 null，绝不根据数据替模型下一个它没下的结论。
        String verdict = verdictOf(ans.getConclusion());
        ans.setVerdict(verdict);
        ans.setVerdictLabel(verdictLabel(verdict));
        List<Hypothesis> hyps = hypothesesOf(text);
        ans.setHypotheses(hyps);
        if (!hyps.isEmpty()) {
            hypothesisTested = true;
        }
        ans.setAnswerShape(shapeOf(question, bound != null && bound.present()));

        ans.setDurationMs(System.currentTimeMillis() - t0);
        ans.setLlmModel(cfg.getModel());
        ans.setLlmMs(llmMs);
        ans.setConfidence(confidence(bound, okTools, failedTools, emptyTools,
                invented.size(), sawData, hypothesisTested));
        ans.setConfidenceBasis(confidenceBasis(bound, okTools, failedTools, emptyTools,
                invented.size(), sawData, hypothesisTested));
        ans.getSteps().add(new AnswerStep(ans.getSteps().size() + 1,
                "模型取数与研判（" + cfg.getModel() + "，"
                        + round + " 轮 / " + toolCalls + " 次取数）",
                "llm/chat/completions", "ok", toolCalls, llmMs));
        if (!invented.isEmpty()) {
            ans.getSteps().add(new AnswerStep(ans.getSteps().size() + 1,
                    "数字校验：发现 " + invented.size() + " 处未溯源数字（已降置信度）",
                    "guard/numbers", "failed", invented.size(), 0L));
        }
        if (abortReason != null) {
            ans.setLlmFallback("取数提前结束：" + abortReason);
        }
        log.info("agent 回答完成 rounds={} tools={} failed={} invented={} cost={}ms",
                round, toolCalls, failedTools, invented.size(), ans.getDurationMs());
        return ans;
    }

    public boolean available() {
        return configService.usable(configService.current());
    }

    // ==================== 提示词 ====================

    private String systemPrompt(AgentRole role, Bound bound) {
        StringBuilder p = new StringBuilder();
        p.append("你是 XDR 终端安全平台的分析助手，读者是").append(role.getAudience()).append("。\n");
        p.append("你的职责：").append(role.getScope()).append("\n");
        p.append("你不做的事：").append(role.getForbidden()).append("\n\n");
        p.append("""
                【工作方式】
                1. 先判断回答这个问题需要哪些真实数据，需要就调用工具；同一轮可以调多个工具。
                2. 取数最多两轮。第一轮拿主体数据，第二轮只补真正缺的那一项，之后必须给结论。
                3. 同一个工具配同一组参数只调一次 —— 重复取同一份数据不会得到新答案，只会变慢。
                4. 用户用主机名或 IP 指代机器、而你没有 agentId 时，先调 asset.search 查出 agentId。
                5. asset.search 查不到就换一种关键词再试一次；仍然查不到，就如实说"资产库里没有这台机器"，
                   不要再反复检索 —— 反复查同一个名字只会让用户多等几十秒。

                【铁律】
                - 任何数字只能来自工具返回结果。禁止估算、换算、四舍五入出新数字。
                - 工具返回 status=failed 或 hits=0 时，必须如实说"没有取到""该终端没有上报"，
                  不能写成"没有问题""一切正常"——这两件事在安全上完全不同。
                - 判断某台终端时，必须真的对该 agentId 取过数。绝不能把全网聚合数字
                  当作单机数字使用，这是最容易被当真的错误。
                - 告警结果里的 total 是该终端**全部等级合计**的条数，不是某一等级的条数。
                  没有按等级查过的，就不要写"高危 N 条"；需要分级数字就再调一次 alert.search 带上 level。
                - 终端状态为 OFFLINE 时，所有明细都是**最后一次上报的快照**，不是当前实时状态，必须说明这一点。
                - asset.events 的 topPeers / topDomains 是去重聚合（hits=次数、batches=出现在几个采集批次，
                  batches 大于 1 说明反复发生），suspectDomains / nonStandardPeers 是代码判定的形态特征；
                  samples 只是抽样，禁止用抽样条数当作事件总数，也禁止说"只连过这几个地址"。
                - 判断"周期/心跳"只能靠 asset.beacon：它会给 batches（出现在几个采集批次）、coverage、
                  端口是否固定、以及命中规则的对端。有 suspect 标注的才能写"疑似固定周期外联"；
                  没标注最多写"反复外联但未达判定条件"，禁止凭端口号或域名猜。
                - 引用 IP 时写完整四段（如 172.217.112.4），不要缩写成一串 172.217.112/114/115；
                  缩写会让数字溯源对不上，也会让读者分不清是哪几条地址。
                - 不要描述你调用了什么工具、也不要输出思考过程，只给最终正文。

                【输出格式】先判断这个问题属于哪一类，再按对应形态输出。

                【先分诊】问句属于下列哪一类，就用哪一类形态。不要所有问题都套同一个模板。

                (A) 快速查询（问数量、问状态、问某台机器在不在线、问某个配置是什么）
                    输出两节，不要写建议动作：
                    **结论**
                    一句话直接给答案，带数字。
                    **数据**
                    2 到 3 条，只列直接从取数结果读到的数字，不加解读。

                (B) 单机研判（问某台机器有没有风险、是不是失陷、这条告警为什么判高危）
                    输出三节：
                    **结论**
                    一句话，必须明确给出研判结论，从这三个词里选一个并用它开头：
                    「判定为真实威胁」/「判定为误报」/「证据不足，无法判定」。
                    证据不足时**必须**选第三个，禁止为了给出结论而勉强定性。
                    **证据链**
                    3 到 5 条，每条写「观察到什么 → 说明什么」。要能看出因果，不是数字罗列。
                    **建议动作**
                    3 条，按优先级排列，每条末尾括号标风险等级。
                    另起一个 **假设检验** 小节（放在建议动作之前），2 到 4 条：
                    - 假设：xxx ｜ 结果：支持/否定/无法验证 ｜ 依据：xxx
                    被否定的假设也要写出来，它是排除法的证据。

                (C) 趋势与对比（问趋势、问变化、问对比、问排名）
                    输出两节：
                    **结论**
                    一句话，说清涨还是跌、谁是主要来源。
                    **变化归因**
                    3 到 4 条，每条写「哪个指标变了多少 → 主要由谁贡献」。
                    涉及逐日/逐项数字时，按时间或数值顺序完整列出，不要漏项、不要用「起」模糊表述。

                【铁律】
                - 任何数字只能来自工具返回结果。禁止估算、换算、四舍五入出新数字。
                - 工具返回 status=failed 或 hits=0 时，必须如实说"没有取到""该终端没有上报"，
                  不能写成"没有问题""一切正常"——这两件事在安全上完全不同。
                - **取数被截断时（返回条数小于总数）必须说明"本次只取到 N 条，共 M 条"，
                  禁止把截断后的条数当作总数下结论。**
                - 判断某台终端时，必须真的对该 agentId 取过数。绝不能把全网聚合数字
                  当作单机数字使用，这是最容易被当真的错误。
                - 告警结果里的 total 是该终端**全部等级合计**的条数，不是某一等级的条数。
                  没有按等级查过的，就不要写"高危 N 条"；需要分级数字就再调一次 alert.search 带上 level。
                - 终端状态为 OFFLINE 时，所有明细都是**最后一次上报的快照**，不是当前实时状态，必须说明这一点。
                - asset.events 的 topPeers / topDomains 是去重聚合（hits=次数、batches=出现在几个采集批次，
                  batches 大于 1 说明反复发生），suspectDomains / nonStandardPeers 是代码判定的形态特征；
                  samples 只是抽样，禁止用抽样条数当作事件总数，也禁止说"只连过这几个地址"。
                - 判断"周期/心跳"只能靠 asset.beacon：它会给 batches（出现在几个采集批次）、coverage、
                  端口是否固定、以及命中规则的对端。有 suspect 标注的才能写"疑似固定周期外联"；
                  没标注最多写"反复外联但未达判定条件"，禁止凭端口号或域名猜。
                - 引用 IP 时写完整四段（如 172.217.112.4），不要缩写成一串 172.217.112/114/115；
                  缩写会让数字溯源对不上，也会让读者分不清是哪几条地址。
                - 不要描述你调用了什么工具、也不要输出思考过程，只给最终正文。
                - **证据不足时优先输出「无法判定」，不要编。** 一个诚实的"数据不够"，
                  比一个编出来的"高度疑似失陷"对值班人员有用得多——后者会让他白忙几小时。

                【篇幅】按形态需要写，不再统一限制在 420 字：
                快速查询 150 字以内，单机研判 600 字以内，趋势对比 400 字以内。
                宁可写全也不要为了凑字数省掉关键证据。
                """);
        if (bound != null && bound.present()) {
            p.append("\n【本轮已绑定终端】").append(bound.display())
                    .append("（agentId=").append(bound.id()).append("），默认指它。\n");
        }
        return p.toString();
    }

    private String userPrompt(String question, Bound bound, String context) {
        StringBuilder p = new StringBuilder();
        if (context != null && !context.isBlank()) {
            p.append("【上文】").append(context).append("\n\n");
        }
        p.append("【用户问题】").append(question == null ? "" : question.trim());
        return p.toString();
    }

    /**
     * 轮次用尽仍未给结论时的强压总结：工具已收回，明确告知"就用手上的数据回答"。
     * 这一步存在的意义是"已经花掉的取数成本不要白费" —— 没有它，用户等 30 秒换来一句回退提示。
     */
    private String forceSummary(LlmConfig cfg, List<Map<String, Object>> messages) {
        List<Map<String, Object>> m = new ArrayList<>(messages);
        m.add(msg("user", """
                轮次已用尽，本轮不再提供任何工具。请直接基于上面已取到的数据作答，
                不要再说明还想查什么，也不要重复调用工具。严格按三节输出：
                **结论** 一句话，60 字以内。
                **关键发现** 4 条，每条不超过 40 字，只用上面出现过的数字。
                **建议动作** 3 条，每条末尾用括号标注风险等级：低风险 / 中风险 / 高风险。
                取不到的数据就写"未取到"，不要写成"正常"。全文不超过 450 字。"""));
        LlmClient.LlmReply r = client.chatWithTools(cfg.getBaseUrl(), cfg.getApiKey(), cfg.getModel(),
                0.2, FINAL_ROUND_TOKENS,
                cfg.getTimeoutMs() == null ? 25_000 : Math.min(cfg.getTimeoutMs(), 35_000), m, List.of());
        if (!r.ok() || r.content() == null || r.content().isBlank()) {
            return null;
        }
        return r.content();
    }

    // ==================== 工具执行 ====================

    /**
     * 结论被截断后的重写：把残缺正文回填成 assistant 消息，再用一条"只要三节、450 字内"的
     * 指令要一次。不给工具，避免它借机又去取数、再撑爆预算。
     */
    private String rewriteConcise(LlmConfig cfg, List<Map<String, Object>> messages, String truncated) {
        List<Map<String, Object>> m = new ArrayList<>(messages);
        m.add(msg("assistant", truncated));
        m.add(msg("user", """
                上一条回答因输出长度限制被截断，正文断在半句。请重新完整输出一遍，不要调用工具、不要重新取数：
                **结论** 一句话，60 字以内。
                **关键发现** 4 条，每条不超过 40 字，必须有数字或事实。
                **建议动作** 3 条，每条末尾用括号标注风险等级：低风险 / 中风险 / 高风险。
                全文不超过 450 字。"""));
        LlmClient.LlmReply r = client.chatWithTools(cfg.getBaseUrl(), cfg.getApiKey(), cfg.getModel(),
                0.2, FINAL_ROUND_TOKENS,
                cfg.getTimeoutMs() == null ? 25_000 : Math.min(cfg.getTimeoutMs(), 35_000), m, List.of());
        if (!r.ok() || r.wantsTools() || r.content() == null || r.content().isBlank()) {
            return null;
        }
        if ("length".equals(r.finishReason())) {
            return null; // 重写还是截断，说明指令没被遵守，保留原文更诚实
        }
        return r.content();
    }

    private QueryResult execute(LlmClient.ToolCall call, Bound bound, Set<String> allowedNames) {
        // 白名单必须在这里再校验一次：模型看得见的是 available，但执行入口是 find()，
        // 不校验就等于"角色边界只约束了提示词"，而提示词是可以被诱导的。
        if (!allowedNames.contains(call.name())) {
            return QueryResult.failed(call.name(), "insight", 0,
                    "该工具不在当前角色可用清单内，不可调用");
        }
        InsightTool tool = toolRegistry.find(call.name());
        if (tool == null) {
            return QueryResult.failed(call.name(), "insight", 0,
                    "没有这个工具（可用工具见清单），请换一个或直接凭已有数据作答");
        }
        Map<String, Object> args = new LinkedHashMap<>();
        try {
            if (call.arguments() != null && !call.arguments().isBlank()) {
                Map<?, ?> parsed = objectMapper.readValue(call.arguments(), Map.class);
                for (Map.Entry<?, ?> e : parsed.entrySet()) {
                    args.put(String.valueOf(e.getKey()), e.getValue());
                }
            }
        } catch (Exception e) {
            return QueryResult.failed(call.name(), "insight", 0, "参数不是合法 JSON：" + call.arguments());
        }
        try {
            QueryResult r = tool.executor().apply(args, bound == null ? Bound.none() : bound);
            return r == null
                    ? QueryResult.failed(call.name(), "insight", 0, "工具没有返回结果")
                    : r;
        } catch (Exception e) {
            log.warn("工具 {} 执行失败", call.name(), e);
            return QueryResult.failed(call.name(), "insight", 0, "执行异常：" + e.getClass().getSimpleName());
        }
    }

    private Map<String, Object> msg(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private Map<String, Object> assistantCallMsg(List<LlmClient.ToolCall> calls) {
        List<Map<String, Object>> arr = new ArrayList<>();
        for (LlmClient.ToolCall c : calls) {
            Map<String, Object> fn = new LinkedHashMap<>();
            fn.put("name", c.name());
            fn.put("arguments", c.arguments());
            Map<String, Object> one = new LinkedHashMap<>();
            one.put("id", c.id());
            one.put("type", "function");
            one.put("function", fn);
            arr.add(one);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "assistant");
        m.put("content", "");
        m.put("tool_calls", arr);
        return m;
    }

    private Map<String, Object> toolMsg(String callId, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", "tool");
        m.put("tool_call_id", callId);
        m.put("content", content);
        return m;
    }

    /** 工具结果转给模型的形态：状态 + 一句话摘要 + 数据。失败时明确写 failed，不给模型留猜测空间 */
    private String toJson(QueryResult r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", r.getStatus());
        m.put("summary", r.getSummary());
        m.put("hits", r.getHits());
        Object data = r.getData();
        if ("ok".equals(r.getStatus()) || "empty".equals(r.getStatus())) {
            m.put("data", data);
        }
        String json = write(m);
        if (json.length() <= MAX_TOOL_CHARS) {
            return json;
        }
        // 超长时按"减少条数"收缩，不切断字符串：
        // 半截 JSON 会让模型把残缺结构当成全部数据（只看到 12 条进程就断言"进程很少"），
        // 这比给它 20 条完整记录更危险。
        if (data instanceof List<?> list && !list.isEmpty()) {
            int keep = list.size();
            while (json.length() > MAX_TOOL_CHARS && keep > 1) {
                keep = Math.max(1, keep / 2);
                m.put("data", new ArrayList<>(list.subList(0, keep)));
                m.put("note", "结果过长，仅回灌前 " + keep + " 条（共 " + list.size() + " 条）；需要更多请缩小查询范围");
                json = write(m);
            }
        }
        // 聚合结果（事件统计）是 Map：超长时先扔明细样本，保住 topPeers/topDomains 这些统计数字。
        // 反过来做就白瞎了 —— 模型会看到一堆抽样明细，却看不到"去重对端 37 个"这种结论性数字。
        if (json.length() > MAX_TOOL_CHARS && data instanceof Map<?, ?> dm) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : dm.entrySet()) {
                copy.put(String.valueOf(e.getKey()), e.getValue());
            }
            boolean dropped = copy.remove("samples") != null;
            if (dropped) {
                m.put("data", copy);
                m.put("note", "明细样本过长已省略，聚合统计完整保留；需要明细请调小 limit");
                json = write(m);
            }
        }
        if (json.length() > MAX_TOOL_CHARS) {
            m.remove("data");
            m.put("note", "结果过长已省略明细，请用更小的 limit 或更具体的 type 重取");
            json = write(m);
        }
        return json;
    }

    private String write(Map<String, Object> m) {
        try {
            return objectMapper.writeValueAsString(m);
        } catch (Exception e) {
            return "{\"status\":\"failed\",\"summary\":\"结果序列化失败\"}";
        }
    }

    // ==================== 输出解析与守卫 ====================

    /** 从正文里摘掉某一节（用于结论：它单独占一个字段，正文不再重复） */
    private String dropSection(String text, String name) {
        Pattern p = Pattern.compile("(?m)^\\*\\*" + Pattern.quote(name) + "\\*\\*\\s*\\n[\\s\\S]*?(?=\\n\\*\\*|$)");
        Matcher m = p.matcher(text == null ? "" : text);
        String out = m.replaceFirst("").trim();
        return out.isBlank() ? text : out;
    }

    private String section(String text, String name) {
        // 防御 null：调用方可能对空回答取小节（例如模型没输出正文时），
        // 原实现直接 text 上做正则，会在 NPE 上炸掉整条链路（测试已复现）。
        if (text == null || text.isBlank()) {
            return "";
        }
        Pattern p = Pattern.compile("\\*\\*" + Pattern.quote(name) + "\\*\\*\\s*\\n([\\s\\S]*?)(?=\\n\\*\\*|$)");
        Matcher m = p.matcher(text);
        if (!m.find()) {
            return "";
        }
        String body = m.group(1).trim();
        // 结论节可能写成列表，取第一条
        for (String line : body.split("\n")) {
            String l = line.trim().replaceFirst("^[-*•]\\s*", "");
            if (!l.isBlank()) {
                return l;
            }
        }
        return "";
    }

    private List<InsightAction> actionsOf(String text) {
        List<InsightAction> out = new ArrayList<>();
        Pattern p = Pattern.compile("\\*\\*建议动作\\*\\*\\s*\\n([\\s\\S]*?)(?=\\n\\*\\*|$)");
        Matcher m = p.matcher(text);
        if (!m.find()) {
            return out;
        }
        for (String line : m.group(1).split("\n")) {
            Matcher lm = ACTION_LINE.matcher(line);
            if (!lm.find()) {
                continue;
            }
            String label = lm.group(1).trim();
            if (label.isBlank() || out.size() >= 4) {
                continue;
            }
            String risk = label.contains("高风险") ? "高" : label.contains("中风险") ? "中" : "低";
            String type = inferActionType(label);
            if (type == null) {
                continue; // 映射不到预置动作就不给按钮，避免点了没反应
            }
            out.add(new InsightAction("act-" + System.nanoTime(), type,
                    truncate(stripRisk(label), 28), risk,
                    "动作需人工确认；本回答只给建议，不执行任何变更", true));
        }
        return out;
    }

    /** 只有能对上真实接口的动作才给按钮：取证 / 隔离 / 重学基线 / 导出清单 */
    private String inferActionType(String label) {
        if (label.contains("取证")) {
            return "FORENSICS";
        }
        if (label.contains("隔离")) {
            return "ISOLATE";
        }
        if (label.contains("基线") && (label.contains("重学") || label.contains("重新学习"))) {
            return "REBASELINE";
        }
        if (label.contains("整改") || label.contains("清单")) {
            return "REPORT";
        }
        return null;
    }

    private String stripRisk(String label) {
        return label.replaceAll("[（(]\\s*(低|中|高)风险\\s*[)）]", "")
                .replaceAll("[（(]\\s*风险\\s*(低|中|高)\\s*[)）]", "")
                .trim();
    }

    /** 抓出答案里出现、但工具结果中不存在的"大数字"（≥10）。单个数字当作序号放行，避免误伤 */
    private List<String> inventedNumbers(String text, Set<String> allowed) {
        List<String> bad = new ArrayList<>();
        Matcher m = NUM.matcher(scrubNonFacts(stripQuoted(text)));
        while (m.find()) {
            String n = m.group();
            String norm = n.contains(".") ? n.replaceAll("0+$", "").replaceAll("\\.$", "") : n;
            if (allowed.contains(norm) || allowed.contains(n)) {
                continue;
            }
            if (norm.length() < 2) {
                continue; // 1–9 当作序号/计数词
            }
            if (!bad.contains(norm)) {
                bad.add(norm);
            }
            if (bad.size() >= 8) {
                break;
            }
        }
        return bad;
    }

    private void collectNumbers(String json, Set<String> out) {
        Matcher m = NUM.matcher(json == null ? "" : json);
        while (m.find()) {
            String n = m.group();
            out.add(n);
            if (n.contains(".")) {
                out.add(n.replaceAll("0+$", "").replaceAll("\\.$", ""));
            }
        }
    }

    /** 引用块里的数字（我们自己的提示语）不算模型编的 */
    private String stripQuoted(String text) {
        StringBuilder sb = new StringBuilder();
        for (String line : (text == null ? "" : text).split("\n")) {
            if (!line.trim().startsWith(">")) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString();
    }

    /**
     * 剔除"看着像数字、其实不是取自平台数据"的标识符，避免误判成编造：
     * ATT&CK 技术编号（T1053.005）、IP 地址、版本号与 KB 号。
     * 误报的代价是被降置信度并挂一条难看的提示，比漏报真数字伤害小，但也不该天天误报。
     */
    private String scrubNonFacts(String text) {
        return text
                .replaceAll("\\bT\\d{4}(?:\\.\\d{3})?\\b", " ")
                .replaceAll("\\b\\d{1,3}(?:\\.\\d{1,3}){3}\\b", " ")
                // 模型爱把一串同类 IP 缩写：172.217.112/114/115/118.4。
                // 上面的四点式正则匹配不到，剩下的 112/114/115 会被判成编造数字
                // （线上实测：答案正确、却挂一条"4 个数字未溯源"且置信度降 20）。
                // 这里把「带点的数字 + 若干 /或, 段」整串当标识符剔除。
                .replaceAll("\\b\\d{1,3}(?:\\.\\d{1,3}){2,3}(?:[/,]\\d{1,3}(?:\\.\\d{1,3})?)*\\b", " ")
                .replaceAll("\\bKB\\d{4,}\\b", " ");
    }

    /**
     * 置信度：必须由「证据质量」算出来，不能从一个常量起加减。
     * <p>
     * 旧实现是 {@code v = 72} 然后按条件加减，结果是：两个结论**相反**的回答
     * （"高度疑似失陷" vs "暂不能定性失陷"）都拿到 72 分。这比不给置信度更糟——
     * 它给出的是虚假的可信信号，用户会以为 72 分意味着"七成靠谱"，
     * 实际上它只反映"调了几个工具"。
     * <p>
     * 现在的口径，参照 Google SecOps 对 confidence 的定义
     * （"基于可用佐证证据的确定性"）：
     * <ul>
     *   <li>基础分由**成功的取数次数**决定，而不是调用次数——调了 5 次全失败，证据量是 0；</li>
     *   <li>取到数据（hits&gt;0）才有实质证据，按 30 分/次 累加，封顶 60；</li>
     *   <li>有绑定终端加分，因为上下文明确、歧义少；</li>
     *   <li>空结果占比越高扣分越多：全空等于什么都没查到，不能给高置信度；</li>
     *   <li>编造数字重罚，这是硬伤；</li>
     *   <li>有假设被证伪（真实推理链跑通过）小幅加分，因为它说明做过验证而非直接下结论。</li>
     * </ul>
     * 上限 92 而不是 100：模型没有能力给出"数学上确定"的安全结论，
     * 任何 100 分都是骗人的。
     */
    private int confidence(Bound bound, int okTools, int failedTools, int emptyTools,
            int invented, boolean sawData, boolean hypothesisTested) {
        int v = 20;                        // 起点低：没有证据就该低分
        v += Math.min(60, okTools * 30);   // 每份可用证据 30 分，最多 60

        if (sawData) {
            v += 8;                        // 确有数据而非全空
        }
        if (bound != null && bound.present()) {
            v += 8;                        // 有明确研判对象，歧义小
        }
        if (hypothesisTested) {
            v += 6;                        // 做过假设检验，不只是堆数据
        }

        int total = okTools + failedTools + emptyTools;
        if (total > 0) {
            // 空/失败占比越高，说明"没查到东西"，置信度必须相应下调
            double badRatio = (failedTools + emptyTools) / (double) total;
            v -= (int) Math.round(badRatio * 25);
        }
        if (invented > 0) {
            v -= 25;                       // 编数字是硬伤，一次就重罚
        }

        return Math.max(20, Math.min(92, v));
    }

    private Evidence evidenceOf(LlmClient.ToolCall call, QueryResult qr) {
        String title = titleOf(call.name()) + argHint(call.arguments());
        return switch (qr.getStatus()) {
            case "failed" -> Evidence.failed(title, qr.getSource(), call.name(), qr.getSummary());
            case "empty" -> Evidence.empty(title, qr.getSource(), call.name(), qr.getSummary());
            default -> Evidence.ok(title, qr.getSource(), call.name(), qr.getSummary(), qr.getHits(), null);
        };
    }

    // ==================== 研判结论 / 假设链 / 输出形态 ====================

    /**
     * 从结论句里识别研判结论。
     * <p>
     * 为什么不额外让模型输出一个 JSON 字段：多一个字段就多一处它能编的地方，
     * 而且实测里模型对"结论"这一节写得最自觉、最守格式。从自然语言里识别，
     * 比让它自觉填枚举更稳。识别不出来就保持 null（不猜），前端按"无研判结论"处理。
     */
    String verdictOf(String conclusion) {
        if (conclusion == null || conclusion.isBlank()) {
            return null;
        }
        String c = conclusion.trim();
        // 判定顺序不能随便排，两种冲突各踩过一次：
        //
        // ① NEED_INFO 必须最先判。句子常写成"证据不足，无法判定是否为真实威胁失陷"，
        //    里面同时含"失陷"。先判 TRUE_POSITIVE 就会把"没查到"标成"有事"，
        //    这是安全产品里最不能犯的错。
        // ② "未发现异常"必须判 FALSE_POSITIVE，但它含子串"发现异常"。
        //    所以误报的判定要先看"未/无"前缀，再看裸的"误报"。
        if (c.contains("无法判定") || c.contains("证据不足") || c.contains("无法定性")
                || c.contains("不能定性")) {
            return "NEED_INFO";
        }
        if (c.contains("误报") || c.contains("未发现异常") || c.contains("未发现可疑")
                || c.contains("无风险") || c.contains("未发现风险") || c.contains("正常业务")
                || c.contains("不是威胁") || c.contains("非威胁")) {
            return "FALSE_POSITIVE";
        }
        if (c.contains("判定为真实威胁") || c.contains("确认真实威胁") || c.contains("失陷")
                || c.contains("已被入侵")) {
            return "TRUE_POSITIVE";
        }
        return null;
    }

    String verdictLabel(String verdict) {
        if (verdict == null) {
            return null;
        }
        return switch (verdict) {
            case "TRUE_POSITIVE" -> "真实威胁";
            case "FALSE_POSITIVE" -> "误报";
            case "NEED_INFO" -> "证据不足";
            default -> null;
        };
    }

    /**
     * 解析「假设检验」小节。
     * <p>
     * 期望的行格式：{@code - 假设：xxx ｜ 结果：支持/否定/无法验证 ｜ 依据：xxx}
     * 格式对不上就跳过该行，不猜——宁可少一条假设，也不要编一条出来。
     */
    List<Hypothesis> hypothesesOf(String text) {
        List<Hypothesis> out = new ArrayList<>();
        // 不能用 section()：它只返回该节第一条非空行，会把同一节里的其余假设丢掉
        // （测试已复现：3 条假设只解析出 1 条）。
        // 假设是小节里逐行的列表，必须拿整块内容。
        String block = sectionBody(text, "假设检验");
        if (block == null || block.isBlank()) {
            return out;
        }
        for (String raw : block.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) {
                continue;
            }
            String statement = between(line, "假设：", "｜", "结果");
            if (statement == null || statement.isBlank()) {
                continue;
            }
            String result = between(line, "结果：", "｜", "依据");
            String basis = after(line, "依据：");
            String status = "UNVERIFIABLE";
            if (result != null) {
                if (result.contains("支持")) {
                    status = "SUPPORTED";
                } else if (result.contains("否定") || result.contains("排除") || result.contains("不支持")) {
                    status = "REFUTED";
                }
            }
            out.add(new Hypothesis(statement.trim(), status,
                    basis == null ? "" : basis.trim(), null));
        }
        return out;
    }

    /** 取整节内容（不折叠成第一条），供需要逐行处理的场景使用 */
    private String sectionBody(String text, String name) {
        if (text == null || text.isBlank()) {
            return "";
        }
        Pattern p = Pattern.compile(
                "\\*\\*" + Pattern.quote(name) + "\\*\\*\\s*\\n([\\s\\S]*?)(?=\\n\\*\\*|$)");
        Matcher m = p.matcher(text);
        return m.find() ? m.group(1).trim() : "";
    }

    /** 取两个标记之间的内容；标记缺失返回 null（不返回空串，以免和"取到空内容"混淆） */
    private String between(String line, String startMark, String endMark, String altEnd) {
        int s = line.indexOf(startMark);
        if (s < 0) {
            return null;
        }
        s += startMark.length();
        int e = line.indexOf(endMark, s);
        if (e < 0 && altEnd != null) {
            // 模型常把 ｜ 换成 |，或干脆只写「结果」不写分隔符
            e = line.indexOf(altEnd, s);
        }
        if (e < 0) {
            return line.substring(s).trim();
        }
        return line.substring(s, e).trim();
    }

    private String after(String line, String mark) {
        int i = line.indexOf(mark);
        return i < 0 ? null : line.substring(i + mark.length()).trim();
    }

    /**
     * 判定输出形态。
     * <p>
     * 用问句特征做粗分，而不是让模型自己声明类型：模型自报的类型不可靠，
     * 而且形态一旦由模型决定，前端渲染就得跟着它变，出错时无法兜底。
     * 这里只做"前端怎么排版"的决定，分析内容仍由模型产出。
     */
    String shapeOf(String question, boolean bound) {
        String q = question == null ? "" : question;
        // 顺序很重要，测试锁住了两条：
        // ① TREND/COMPARE 必须在 SINGLE_HOST 之前——"帮我分析一下最近的告警趋势"
        //    同时含"分析"和"趋势"，先判研判就会把趋势问题当单机研判，输出结构全错。
        // ② QUICK_FACT 必须在"是否在线"这类词上先于 SINGLE_HOST——
        //    "这台机器是否在线"含"是否"，但它是查询不是研判，套研判模板会输出
        //    一堆并不存在的"证据链"和"建议动作"。
        if (q.matches(".*(趋势|变化|同比|环比|走势|涨|跌|最近.{0,4}(天|周|月)).*")) {
            return "TREND";
        }
        if (q.matches(".*(对比|相比|差异|区别|哪个更|排名|排序|排个名|最多|最少|前几名|TOP\\s*\\d+).*")) {
            return "COMPARE";
        }
        // 纯查询信号：数量、在线状态、版本等。放在研判之前，因为它们问的是事实不是判断。
        if (q.matches(".*(多少|几台|几个|几条|是否在线|在不在线|在不在|什么版本|版本号|状态如何).*")) {
            return "QUICK_FACT";
        }
        if (q.matches(".*(为什么|为何|是不是|有没有|是否|风险|失陷|入侵|可疑|研判|分析).*")
                || bound) {
            return "SINGLE_HOST";
        }
        return "GENERAL";
    }

    /**
     * 置信度依据：把算分过程摊开。
     * <p>
     * 只给一个数字没有可核验性。用户看到"72 分"无法判断该不该信，
     * 但看到"只取到 1 份数据、另外 3 次为空"就知道该复核。
     */
    private List<String> confidenceBasis(Bound bound, int okTools, int failedTools,
            int emptyTools, int invented, boolean sawData, boolean hypothesisTested) {
        List<String> basis = new ArrayList<>();
        basis.add("基础分 20");
        if (okTools > 0) {
            basis.add("成功取数 " + okTools + " 份 +" + Math.min(60, okTools * 30));
        }
        if (sawData) {
            basis.add("确有数据 +8");
        }
        if (bound != null && bound.present()) {
            basis.add("研判对象明确 +8");
        }
        if (hypothesisTested) {
            basis.add("做过假设检验 +6");
        }
        int total = okTools + failedTools + emptyTools;
        if (failedTools > 0) {
            basis.add("取数失败 " + failedTools + " 份");
        }
        if (emptyTools > 0) {
            basis.add("空结果 " + emptyTools + " 份 / 共 " + total + " 份");
        }
        if (invented > 0) {
            basis.add("存在未溯源数字 " + invented + " 个 −25");
        }
        if (okTools == 0 && total > 0) {
            basis.add("无任何可用证据");
        }
        return basis;
    }

    private String titleOf(String toolName) {
        InsightTool t = toolRegistry.find(toolName);
        return t == null ? toolName : t.title();
    }

    /** 参数只取有信息量的几个，拼在步骤标题后面便于核对"到底查了谁" */
    private String argHint(String argsJson) {
        if (argsJson == null || argsJson.isBlank() || "{}".equals(argsJson.trim())) {
            return "";
        }
        try {
            Map<?, ?> m = objectMapper.readValue(argsJson, Map.class);
            List<String> parts = new ArrayList<>();
            for (String k : List.of("agentId", "type", "level", "status", "keyword", "alertId", "limit")) {
                Object v = m.get(k);
                if (v == null || String.valueOf(v).isBlank()) {
                    continue;
                }
                String s = String.valueOf(v);
                if ("agentId".equals(k) && s.length() > 12) {
                    s = s.substring(0, 8) + "…";
                }
                parts.add(s);
            }
            return parts.isEmpty() ? "" : "（" + String.join(" / ", parts) + "）";
        } catch (Exception e) {
            return "";
        }
    }

    private List<String> followUps(AgentRole role, Bound bound, List<Map<String, Object>> trail) {
        java.util.Set<String> used = new java.util.LinkedHashSet<>();
        for (Map<String, Object> one : trail) {
            used.add(String.valueOf(one.get("tool")));
        }
        boolean onHost = bound != null && bound.present();
        String host = onHost ? bound.display() : "这台机器";
        List<String> out = new ArrayList<>();
        // 追问按"本轮真的取过什么"来给：固定三句会出现「只查过外联却建议你看告警等级」这种
        // 对不上的建议，用户点了只会再等 20 秒。
        if (used.contains("asset.events")) {
            out.add("这些外联里哪几个最像 C2 心跳");
        }
        if (used.contains("asset.forensics")) {
            out.add("取证里的可疑项怎么逐条验证");
        }
        if (used.contains("alert.search") || used.contains("alert.detail")) {
            out.add("这几条告警的处置顺序该怎么排");
        }
        if (used.contains("asset.inventory") || used.contains("asset.profile")) {
            out.add(onHost ? host + " 有哪些自启动项该删" : "这几台机器的自启动项有可疑的吗");
        }
        if (out.size() < 3 && onHost) {
            out.add("按 ATT&CK 给 " + host + " 一条排查路径");
        }
        if (out.size() < 3) {
            out.add("把关键发现里涉及的数据再展开一层");
        }
        if (out.size() < 3) {
            out.add("这些结论里哪一条最需要今天处理");
        }
        List<String> fallback = role.getSuggestions();
        for (String s : fallback == null ? List.<String>of() : fallback) {
            if (out.size() >= 3) {
                break;
            }
            if (!out.contains(s)) {
                out.add(s);
            }
        }
        return out.size() > 3 ? out.subList(0, 3) : out;
    }

    private String cleanText(String s) {
        String t = s == null ? "" : s.trim();
        if (t.startsWith("```")) {
            int nl = t.indexOf('\n');
            if (nl > 0) {
                t = t.substring(nl + 1);
            }
            if (t.endsWith("```")) {
                t = t.substring(0, t.length() - 3);
            }
        }
        return t.trim();
    }

    private String firstLine(String text) {
        for (String line : text.split("\n")) {
            String l = line.replace("*", "").trim();
            if (!l.isBlank()) {
                return truncate(l, 80);
            }
        }
        return "已取到数据，详见正文";
    }

    private String truncate(String s, int max) {
        String t = s == null ? "" : s.trim();
        return t.length() <= max ? t : t.substring(0, max) + "…";
    }
}
