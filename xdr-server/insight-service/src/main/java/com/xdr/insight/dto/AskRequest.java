package com.xdr.insight.dto;

import lombok.Data;

/** 提问体：content 必填；role 为空时沿用会话当前角色 */
@Data
public class AskRequest {

    private String content;
    private String role;
    /** 可选：本轮回填绑定实体，便于"这个问题问的是哪台机器" */
    private String boundType;
    private String boundId;
    private String boundLabel;
}
