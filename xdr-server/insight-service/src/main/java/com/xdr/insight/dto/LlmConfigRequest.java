package com.xdr.insight.dto;

import lombok.Data;

/** 大模型配置的读写载荷：字段为 null 表示"本次不改这一项" */
@Data
public class LlmConfigRequest {

    private Boolean enabled;
    private String baseUrl;
    /** 为空或含掩码（****）时保持原密钥不变 */
    private String apiKey;
    private String model;
    /** wording / analysis / full */
    private String scope;
    private Double temperature;
    private Integer maxTokens;
    private Integer timeoutMs;
}
