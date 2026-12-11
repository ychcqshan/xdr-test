package com.xdr.insight.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 一次回答的完整结构：结论 + 正文 + 依据 + 动作 + 执行过程 + 追问建议 */
@Data
public class InsightAnswer {

    /** 一句话结论 */
    private String conclusion;
    /** 置信度 0-100，规则模式下低于 60 会在正文里标注"需人工复核" */
    private int confidence;
    private String intent;
    private String agentRole;
    /** 回答视角：manage / ops */
    private String perspective;
    /** rule / hybrid */
    private String mode;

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
}
