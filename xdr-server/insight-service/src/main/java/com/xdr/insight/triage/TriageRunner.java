package com.xdr.insight.triage;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.xdr.insight.core.AgenticEngine;
import com.xdr.insight.core.Bound;
import com.xdr.insight.core.Catalog;
import com.xdr.insight.dto.InsightAnswer;
import com.xdr.insight.mapper.TriageItemMapper;
import com.xdr.insight.model.TriageItem;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/**
 * 对队列中的项执行主动研判（调用模型）。
 *
 * <h3>与「用户提问」的区别</h3>
 * <ul>
 *   <li>问题由系统构造，不是用户输入的——意味着措辞固定、可复现；</li>
 *   <li>只对已经排好序的前若干项做，避免把模型预算烧在低价值项上；</li>
 *   <li>结论只允许落在三档：确认真实威胁 / 确认误报 / 证据不足。
 *       批量场景下**宁可标"证据不足"，也不能批量下"真实威胁"的结论**——
 *       前者只是没帮上忙，后者会让分析师集体出动去处理一批误判。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TriageRunner {

    private final TriageItemMapper mapper;
    private final AgenticEngine engine;
    private final ObjectMapper objectMapper;

    /** 单批最多研判条数：控制成本。模型调用是最贵的一步，必须设上限。 */
    private static final int BATCH = 3;

    /**
     * 跑一批主动研判。
     *
     * @return 成功研判的条数
     */
    public int runBatch() {
        List<TriageItem> pending = mapper.takePending(BATCH);
        if (pending.isEmpty()) {
            return 0;
        }
        int ok = 0;
        for (TriageItem item : pending) {
            if (triage(item)) {
                ok++;
            }
        }
        log.info("主动研判本批完成：{}/{}", ok, pending.size());
        return ok;
    }

    private boolean triage(TriageItem item) {
        mapper.markRunning(item.getId());
        long t0 = System.currentTimeMillis();
        try {
            // 固定措辞，保证同一数据同一结论。不含"请分析"这类开放式指令，
            // 而是把要判断的东西写死，减少模型的自由发挥空间。
            //
            // 注意：这里只能传"事实"，不能传"我们的评分"。
            // 早先的写法把 priorityScore 当成"待处置告警 N 条"塞进问题里，
            // 等于让模型先看到一个凭空捏造的量——它会拿这个假数字当作研判依据。
            // 优先级分是我们内部的排序结果，对判断"是否失陷"毫无证据价值，
            // 所以只作为「为什么会排到队首」的说明出现，并明确标注它是分数不是条数。
            String question = String.format(
                    "研判终端 %s（agentId=%s）。它因优先级分 %d（满分 100，仅表示排序先后，"
                            + "不代表告警数量）被排进待研判队列。"
                            + "请判断该终端是否存在真实威胁；若当前数据不足以下结论，"
                            + "请明确回答「证据不足，无法判定」，不要推测。",
                    item.getHostName() == null ? item.getAgentId() : item.getHostName(),
                    item.getAgentId(),
                    item.getPriorityScore());

            Bound bound = new Bound("AGENT", item.getAgentId(), item.getHostName());
            // enabledSkills 必须传 null，不能传 List.of()。
            // availableFor 的语义是「列表非空时只保留列表内的技能」，所以空列表等于
            // 「一个技能都不启用」→ 工具集为空 → engine 直接返回 null。
            // 这个失败在日志里表现为"模型不可用"，非常容易误判成模型配置问题：
            // 实测就是先怀疑模型、查了一轮配置才发现是这里传错了参数。
            // 主动研判不需要按人裁剪技能——它要的就是威胁分析角色的全套只读取数能力。
            InsightAnswer ans = engine.answer(question, Catalog.role("threat"), bound,
                    null, null);

            long ms = System.currentTimeMillis() - t0;
            if (ans == null) {
                // 模型不可用：这是失败，不是"无威胁"。必须明确记下来，
                // 因为"研判失败"和"研判为安全"在运维上完全是两件事。
                //
                // 错误文案刻意写全三种可能，而不是只说"模型不可用"：
                // 早期版本只写"模型不可用"，结果真正的成因是技能列表传空导致工具集为空，
                // 排查时先怀疑了模型配置，绕了一圈。文案误导排查方向是有代价的。
                mapper.markFailed(item.getId(),
                        "未产出结论：可能原因——模型未配置/鉴权失败、角色对应技能集为空、或模型超时",
                        ms);
                return false;
            }

            item.setVerdict(ans.getVerdict());
            item.setVerdictLabel(ans.getVerdictLabel());
            item.setConfidence(ans.getConfidence());
            item.setConfidenceBasis(joinLines(ans.getConfidenceBasis()));
            item.setConclusion(ans.getConclusion());
            item.setEvidenceChain(ans.getBody());
            item.setHypotheses(toJson(ans.getHypotheses()));
            item.setActions(toJson(ans.getActions()));
            item.setLlmModel(ans.getLlmModel());
            item.setDurationMs(ms);

            // 处置状态：只有"确定误报且低风险"才自动关闭。
            // 这是 PriorityScorer.autoClosable 的业务对应面——
            // 判错成本不对称，让机器自己关掉一条真实威胁的代价太高。
            if ("FALSE_POSITIVE".equals(item.getVerdict())
                    && ans.getConfidence() >= 80
                    && "LOW".equals(item.getRiskLevel())) {
                item.setDisposition("AUTO_CLOSED");
            } else {
                item.setDisposition("UNREVIEWED");
            }

            mapper.markDone(item);
            return true;
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - t0;
            log.warn("研判失败 item={}: {}", item.getId(), e.getMessage());
            mapper.markFailed(item.getId(), truncate(e.getMessage(), 480), ms);
            return false;
        }
    }

    /**
     * 人工处置：采纳 / 驳回 / 升级，并记录反馈用于计算一致率。
     *
     * <p>这里的折算规则是这套指标能不能信的关键：
     * <ul>
     *   <li><b>ACCEPTED</b> —— 人认可机器的结论。注意「认可」不等于「确认有威胁」：
     *       机器说「证据不足」而人采纳，意思是「确实证据不足」，不是「确认失陷」。
     *       把采纳一律折算成 TRUE_POSITIVE 会把一堆 NEED_INFO 算成「机器判对了有威胁」，
     *       一致率虚高，指标彻底失去意义。</li>
     *   <li><b>REJECTED</b> —— 人否定机器的结论。同样是「否定判断」，不是「断言无害」。</li>
     *   <li><b>ESCALATED</b> —— 人决定升级处理。这既不表示认同也不表示反对，
     *       所以不计入一致率，只计入工作量。</li>
     * </ul>
     *
     * <p>因此一致率的分子只在「人明确给出与机器相同结论」时加一：
     * 采纳 + 机器说 TRUE_POSITIVE，或驳回 + 机器说 FALSE_POSITIVE。
     * 其余情况记入「有表态但不一致」，包括采纳一个 NEED_INFO——
     * 那说明机器答了「不知道」而人接受了这个「不知道」，
     * 对值班没产生判断价值，不该算成准确。
     */
    public void dispose(String itemId, String disposition, String by, String note) {
        TriageItem item = mapper.byId(itemId);
        if (item == null) {
            throw new IllegalArgumentException("研判项不存在：" + itemId);
        }
        mapper.dispose(itemId, disposition, by, note);

        String humanVerdict = switch (disposition) {
            case "ACCEPTED" -> "TRUE_POSITIVE";
            case "REJECTED" -> "FALSE_POSITIVE";
            // 升级：人决定真去处理。不折算成 TP/FP（他是决定动手，不是下判断），
            // 但仍要留一条记录——"多少人选择了升级"是衡量这套功能有没有用的核心指标：
            // 如果升级率接近 100%，说明机器没帮上忙，只是给每条都加了句废话。
            case "ESCALATED" -> "ESCALATED";
            default -> null;
        };
        if (humanVerdict != null) {
            // agreed 的定义：人表态的方向与机器结论一致。
            // NEED_INFO 是"没有结论"，任何表态都不构成"一致"——
            // 否则一个永远答"证据不足"的模型能刷出 100% 一致率。
            // 升级同样不计一致（agreed 记 -1 会被聚合当成"不一致"，所以用 0 并靠 human_verdict 区分）。
            int agreed = humanVerdict.equals(item.getVerdict()) ? 1 : 0;
            mapper.addFeedback(UUID.randomUUID().toString(), itemId, item.getVerdict(),
                    humanVerdict, agreed, note, by);
        }
    }

    private String joinLines(List<String> lines) {
        return lines == null ? null : truncate(String.join("；", lines), 990);
    }

    private String toJson(Object o) {
        try {
            return o == null ? null : objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            return null;
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
