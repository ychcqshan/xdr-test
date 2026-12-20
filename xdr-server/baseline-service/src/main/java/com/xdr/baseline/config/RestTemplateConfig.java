package com.xdr.baseline.config;

import com.xdr.common.datascope.DataScopeHeaderInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

/**
 * 服务间调用（asset 取采集数据 / threat 上报比对结果）的 HTTP 客户端。
 * <p>
 * 必须设置超时：默认 {@code new RestTemplate()} 连接与读均无上限。
 * 基线比对是批量场景（一次可能比对上千条采集项），若下游慢而无上限，
 * 学习/比对任务会堆积线程，最终整个服务不可用。
 * <p>
 * 取值依据：连接 2s、读 5s。比对任务本身就是异步批量，超时失败可重跑，
 * 因此优先保证服务自身存活，不追求单次调用一定成功。
 * <p>
 * 必须注册 {@link DataScopeHeaderInterceptor}：基线的采集数据来自 asset-service，
 * 缺身份头会让"取哪台机器的数据"这一步脱离组织边界。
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
