package com.xdr.threat.dto;

import lombok.Data;

/**
 * 检测发现查询条件。
 *
 * 与 {@link AlertQuery} 分开而不是复用：告警查询里有一堆告警独有的条件
 * （处置状态、响应动作、威胁类型、IP 片段），检测发现用不上；
 * 硬塞进同一个 DTO 会让两边都不得不传一堆 null，日后加字段更容易误用。
 */
@Data
public class DetectionQuery {

    private Integer page = 1;

    private Integer size = 20;

    /** 终端 agentId（精确） */
    private String agentId;

    /** 规则 ID（精确，用于"只看某条规则"） */
    private String ruleId;

    /** 规则名 / 结论 / 命令行的模糊片段 */
    private String keyword;

    /** CRITICAL / HIGH / MEDIUM / LOW */
    private String severity;

    /** NEW / CONFIRMED / DISMISSED */
    private String status;

    /** 单位片段，按资产库反查 agentId 后收窄 */
    private String unit;

    /** 检测类型，默认全部 */
    private String detectType;

    /** 起始时间 ISO 格式 */
    private String startTime;

    /** 结束时间 ISO 格式 */
    private String endTime;
}
