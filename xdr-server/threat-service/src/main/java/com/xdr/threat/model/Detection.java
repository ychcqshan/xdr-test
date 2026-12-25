package com.xdr.threat.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.xdr.common.model.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.time.LocalDateTime;

/**
 * 检测发现（只检测不告警）。
 *
 * <h3>为什么不复用 Alert</h3>
 * 用户明确要求「先检测不告警」。如果借用 alert 表加个 status 区分，会出现两个问题：
 * 一是所有既有查询（列表、统计、看板、导出）都必须记得排除这类记录，
 * 漏一处就会让"没告警"变成"告警列表里躺着一堆没人认领的记录"；
 * 二是告警处置动作会作用到它身上（executeResponse 会真去杀进程），
 * 对一个尚未研判的检测结论下发处置属于误操作。
 * 独立表让两类数据在物理上就分得开，不需要任何调用方"记得排除"。
 *
 * <h3>为什么有自己的单位列</h3>
 * event 表没有 unit_level1..4，导致数据权限无法在 SQL 层裁剪，
 * 只能"先查全部再内存过滤"——那把越权判定的正确性押在分页逻辑上，
 * 一旦有人改分页或加缓存就会静默越权。这里照 alert 表的做法冗余四列，
 * 让 applyDataScope 能直接落到 WHERE 上。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("`detection`")
public class Detection extends BaseEntity {

    private String agentId;

    /** PROCESS_CHAIN / 后续可扩 MEMORY_ANON_EXEC、FILE_DROP 等 */
    private String detectType;

    private String ruleId;

    private String ruleName;

    /** CRITICAL / HIGH / MEDIUM / LOW，与告警同口径，便于将来一键升级 */
    private String severity;

    /** MITRE ATT&CK 技术号，多个逗号分隔 */
    private String mitre;

    /** 一句话结论，前端列表直接展示 */
    private String summary;

    /** 父进程「名字 + 命令行」可读文本 */
    private String parentText;

    /** 子进程「名字 + 命令行」可读文本 */
    private String processText;

    private Integer parentPid;

    private Integer childPid;

    private String childCmd;

    private String execUser;

    /** 完整进程链 JSON 数组，[根, ..., 父, 子] 顺序 */
    private String chain;

    /** 探针上报的原始事件体 */
    private String rawEvent;

    private String unitLevel1;

    private String unitLevel2;

    private String unitLevel3;

    private String unitLevel4;

    private String ipAddress;

    private String responsiblePerson;

    /** NEW 待研判 / CONFIRMED 确认威胁 / DISMISSED 误报 */
    private String status;

    private String remark;

    private String handledBy;

    private LocalDateTime handledAt;
}
