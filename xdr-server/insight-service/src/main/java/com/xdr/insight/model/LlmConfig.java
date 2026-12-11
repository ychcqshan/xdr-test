package com.xdr.insight.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.xdr.common.model.BaseEntity;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 大模型配置（单行，id 固定 llm-main）。
 * <p>
 * 存库而不是只放配置文件，是为了让管理员在页面上改完立即生效、不用重启服务；
 * 也为了把「谁改的、上次测试结果」留痕。密钥只落库、只出服务端，接口一律返回掩码。
 */
@Data
@EqualsAndHashCode(callSuper = true)
@TableName("llm_config")
public class LlmConfig extends BaseEntity {

    private Integer enabled;
    private String baseUrl;
    private String apiKey;
    private String model;
    /** wording=只润色 / analysis=只追加研判 / full=润色+研判 */
    private String scope;
    private BigDecimal temperature;
    private Integer maxTokens;
    private Integer timeoutMs;
    private String updatedBy;
    private LocalDateTime lastTestAt;
    private Integer lastTestOk;
    private String lastTestMsg;
}
