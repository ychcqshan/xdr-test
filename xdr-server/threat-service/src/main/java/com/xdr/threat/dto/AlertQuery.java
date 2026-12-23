package com.xdr.threat.dto;

import lombok.Data;
import org.springframework.format.annotation.DateTimeFormat;

import java.time.LocalDateTime;

/**
 * 告警列表查询条件。
 *
 * <h3>为什么从 11 个方法参数改成对象</h3>
 * 原先 {@code listAlerts(int, int, String, String, ...)} 已有 11 个位置参数，
 * 全是 {@code String}，新增条件时"传错一格"编译期完全发现不了 —— 例如把
 * {@code unitLevel1} 与 {@code unitLevel2} 顺序写反，只会表现为"筛选出来的数据不对"。
 * 改成对象后由 Spring 按字段名绑定，从结构上消除这类错位。
 *
 * <h3>为什么不用 @RequestParam 逐个声明</h3>
 * GET 请求的参数绑定本来就是按名字匹配，用 POJO 接收不改变前端调用方式
 * （{@code /api/v1/alerts?page=1&level=HIGH} 照旧可用），却省掉 16 行样板。
 *
 * <h3>默认值</h3>
 * {@code page}/{@code size} 用字段初始值而非 {@code @RequestParam(defaultValue)}：
 * 请求未携带该参数时 Spring 保留初始值；携带了空串（{@code ?size=}）时由 Service 兜底修正。
 */
@Data
public class AlertQuery {

    /** 页码，从 1 开始 */
    private int page = 1;

    /** 每页条数，Service 侧会夹到 [1, MAX_PAGE_SIZE] */
    private int size = 20;

    /** CRITICAL / HIGH / MEDIUM / LOW */
    private String level;

    /** NEW / ACKNOWLEDGED / RESOLVED / IGNORED */
    private String status;

    /** 精确匹配某台终端 */
    private String agentId;

    /** FILELESS / INTRUSION_TRACE / BASELINE_VIOLATION / ... */
    private String threatType;

    /**
     * 受影响终端 IP，模糊匹配。
     *
     * 用 LIKE 而不是等值：运维排查时通常只记得网段（{@code 192.168.1.}），
     * 要求输入完整 IP 会让这个条件形同虚设。
     */
    private String ipAddress;

    /**
     * 关键词，跨 title / description / 终端标识 / IP 模糊匹配。
     *
     * 用于"我记得告警里有 PowerShell 这个词"这类模糊回忆场景，
     * 是时间范围之外最常用的一类检索。
     */
    private String keyword;

    /**
     * 所属单位，模糊匹配 unit_level1..4 任一列。
     *
     * 前端只有"所属单位"一个输入框，无法预知用户想按第几级筛，
     * 所以四级各 LIKE 一次再取并集。原先前端传的是 {@code unit}，
     * 而后端从未声明该参数 —— Spring 直接忽略未知参数，筛选静默失效，
     * 表现为"输入单位后点查询，结果一条没少"。
     */
    private String unit;

    /** 一级单位，精确匹配 */
    private String unitLevel1;

    /** 二级单位，精确匹配 */
    private String unitLevel2;

    /** 三级单位，精确匹配 */
    private String unitLevel3;

    /** 四级单位，精确匹配 */
    private String unitLevel4;

    /** 责任人，精确匹配 */
    private String responsiblePerson;

    /**
     * 发现时间下界（含）。ISO-8601，如 {@code 2026-12-23T00:00:00}。
     *
     * 前端 el-date-picker 用 value-format="YYYY-MM-DDTHH:mm:ss" 保证格式一致，
     * 不用时间戳：时间戳的时区语义在前后端之间最容易出错，而这里所有时间都是
     * 本地运维人员眼中的"北京时间"。
     */
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
    private LocalDateTime startTime;

    /** 发现时间上界（含）。语义同上 */
    @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
    private LocalDateTime endTime;
}
