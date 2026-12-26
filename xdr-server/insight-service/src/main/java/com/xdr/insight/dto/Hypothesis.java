package com.xdr.insight.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 一条假设及其检验结果。
 * <p>
 * 为什么要把"被否定的假设"也留下来：排除法是安全研判里最常用的方法，
 * "试过这条路径、排除了"和"确认了那条路径"同样有价值。旧版实现只输出结论，
 * 导致同一台机器被反复从零分析，谁也不知道哪些方向已经试过。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class Hypothesis {

    /** 假设内容，例如「该进程是攻击者投放的持久化后门」 */
    private String statement;

    /**
     * 检验结果：
     * <ul>
     *   <li>{@code SUPPORTED} —— 取数结果支持该假设</li>
     *   <li>{@code REFUTED} —— 取数结果否定该假设（排除了一条路径）</li>
     *   <li>{@code UNVERIFIABLE} —— 数据不足，无法验证（要明确写出来，不能装作验证过）</li>
     * </ul>
     */
    private String status;

    /** 支撑该判定的证据摘要，必须引用真实取数结果，不允许是推测 */
    private String evidence;

    /** 这条假设是怎么被验证的（用了哪个数据源 / 哪次取数） */
    private String verifiedBy;
}
