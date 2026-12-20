package com.xdr.threat.config;

import com.xdr.common.datascope.DataScopeHeaderInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

/**
 * 服务间调用（asset 取资产信息 / policy 下发处置指令）的 HTTP 客户端。
 * <p>
 * 必须设置超时：默认 {@code new RestTemplate()} 的连接与读都没有上限。
 * 这里的风险比其它服务更高——{@code executeResponse()} 要把处置指令推到
 * policy-service，若该服务假死而此处无限等待，告警处置接口会一起挂住，
 * 前端表现为"点处置没反应"。
 * <p>
 * 取值依据：连接 2s、读 5s。处置指令下发是写操作，宁可按失败返回让用户重试，
 * 也不要无限挂起占用线程。
 * <p>
 * 必须注册 {@link DataScopeHeaderInterceptor}：告警列表要从 asset-service
 * 补齐单位与责任人，这一步若丢掉身份头，补出来的字段会按"全网可见"取，
 * 与告警本身的范围不一致。
 */
@Configuration
public class RestTemplateConfig {

    @Value("${xdr.http.connect-timeout-ms:2000}")
    private int connectTimeoutMs;

    @Value("${xdr.http.read-timeout-ms:5000}")
    private int readTimeoutMs;

    @Bean
    public RestTemplate restTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectTimeoutMs);
        factory.setReadTimeout(readTimeoutMs);
        RestTemplate restTemplate = new RestTemplate(factory);
        restTemplate.getInterceptors().add(new DataScopeHeaderInterceptor());
        return restTemplate;
    }
}
