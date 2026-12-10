package com.xdr.insight.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.xdr.common.model.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

/** 消息：结论 / 正文 / 结构化载荷分开存，列表与摘要查询不必解析大字段 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("chat_message")
public class ChatMessage extends BaseEntity {

    private String sessionId;
    /** user / assistant */
    private String role;
    private String agentRole;
    private String content;
    private String answer;
    /** JSON：evidence[] / actions[] / steps[] / confidence / mode */
    private String payload;
    private String intent;
    /** rule / hybrid */
    private String mode;
    private Integer durationMs;
}
