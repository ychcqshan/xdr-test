package com.xdr.insight.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 一次回答的完整结构：结论 + 正文 + 依据 + 动作 + 执行过程 + 追问建议 */
@Data
public class InsightAnswer {

    /** 一句话结论 */
    private String conclusion;
    /** 置信度 0-100，由证据质量算出（见 AgenticEngine#confidence），不是常量加减 */
    private int confidence;
    /**
     * 置信度的**依据**，逐条列出加减分原因，例如
     * 「成功取数 3 份 +90」「空结果 1 份 / 共 4 份 −6」「有明确研判对象 +8」。
     * <p>
     * 为什么要把算分过程暴露出来：一个孤零零的"72 分"没有任何可核验性，
     * 用户无法判断该不该信。把依据摊开，他至少能看到"这个分数是因为只取到 1 份数据"，
     * 从而自己决定要不要复核。Google SecOps 把 confidence 定义为
     * "基于可用佐证证据的确定性"，这里就是那句话的具体化。
     */
    private List<String> confidenceBasis = new ArrayList<>();

    private String intent;
    private String agentRole;
    /** 回答视角：manage / ops */
    private String perspective;
    /** rule / hybrid / agent */
    private String mode;

    /**
     * 研判结论。仅在**研判类**问题上有值，快速查询类为 null。
     * <ul>
     *   <li>{@code TRUE_POSITIVE} —— 有实质风险，需要人处置</li>
     *   <li>{@code FALSE_POSITIVE} —— 确认无害，可关闭</li>
     *   <li>{@code NEED_INFO} —— 证据不足以定性，必须补数据或人工介入</li>
     * </ul>
     * 参考 Charlotte AI 的 Verdict 与 Google SecOps Triage Agent 的 TP/FP 二分类；
     * 这里多了 NEED_INFO 一档，因为实测中最常见的坏行为是"数据没取到却强行下结论"
     * （旧版实测：同一台机器一次答"高度疑似失陷"、一次答"暂不能定性"）。
     * 明确留出"无法判定"这一档，模型才不必编。
     */
    private String verdict;
    /** verdict 的中文短标签，前端直接展示，避免前端再维护一份映射 */
    private String verdictLabel;

    /**
     * 假设检验链：模型提出的关键假设，以及每条假设被取数结果支持还是否定。
     * <p>
     * 这是"真实推理链"的落地形式。没有它，模型的输出只是一堆并列的数字；
     * 有了它，读者能看出"它想过什么、怎么否掉的"。
     * 否掉的假设同样有价值——它是排除法的证据，能防止下一个人重复排查。
     */
    private List<Hypothesis> hypotheses = new ArrayList<>();

    private String body;
    private List<Evidence> evidence = new ArrayList<>();
    private List<InsightAction> actions = new ArrayList<>();
    private List<AnswerStep> steps = new ArrayList<>();
    /** 追问建议：点一下就能继续，避免演示时"接下来问什么"卡壳 */
    private List<String> followUps = new ArrayList<>();
    private long durationMs;
    /** 实际参与改写的模型名（未启用模型时为空） */
    private String llmModel;
    /** 模型调用耗时；失败时也记，便于判断是超时还是守卫拦下 */
    private long llmMs;
    /** 模型未生效时的原因（超时/守卫拦截/鉴权失败），为空表示要么没用模型、要么用得正常 */
    private String llmFallback;
    /**
     * 输出形态。前端据此选择渲染方式，而不是所有回答都套同一个三段式模板。
     * 取值：{@code QUICK_FACT}（快速查询）、{@code SINGLE_HOST}（单机研判）、
     * {@code TREND}（趋势分析）、{@code COMPARE}（对比分析）、{@code GENERAL}。
     */
    private String answerShape;
}
