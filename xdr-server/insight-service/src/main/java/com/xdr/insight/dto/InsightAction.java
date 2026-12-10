package com.xdr.insight.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 待确认动作。智能体只产出方案与影响面，执行必须人工点确认（设计文档 11.1 第 ③ 段）。
 * S1 阶段所有动作一律 needConfirm=true，且没有任何自动执行路径。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class InsightAction {

    private String id;
    private String type;
    private String label;
    private String risk;
    private String impact;
    private boolean needConfirm;
}
