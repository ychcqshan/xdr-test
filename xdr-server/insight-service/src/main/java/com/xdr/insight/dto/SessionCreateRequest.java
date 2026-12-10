package com.xdr.insight.dto;

import lombok.Data;

/** 新建会话请求 */
@Data
public class SessionCreateRequest {

    private String title;
    /** overview / threat / response / compliance */
    private String agentRole;
    private String boundType;
    private String boundId;
    private String boundLabel;
}
