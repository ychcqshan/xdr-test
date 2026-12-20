package com.xdr.insight.config;

import com.xdr.common.datascope.DataScopeHeaderInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

/**
 * 服务间调用（asset / baseline / threat / policy / compliance 取数）的 HTTP 客户端。
 *
 * <h3>为什么读超时要 8s 而不是 5s</h3>
 * asset.beacon 的外联聚合要在库内扫 JSON 明细，72 小时窗口实测 3~6s，
 * 卡在 5s 上会被误判成"资产服务无响应"——取数其实成功了，只是慢了几秒。
 * 其余接口都在 1s 内，放宽不影响正常链路。
 * <p>
 * 注意：LlmClient 不用这个 RestTemplate，它走独立的 JDK HttpClient
 * （大模型读超时要 30s，与内部服务的 8s 不是一个量级，混用会互相牵制）。
 *
 * <h3>为什么必须注册 DataScopeHeaderInterceptor（本版本最重要的修复）</h3>
 * 智能问答的工具链全部经过这里向下游取数。缺这一层时，下游服务收到的请求
 * 不带 {@code X-User-*} 头，{@code DataScope.current()} 判成"不受限"，
 * 于是**二级单位的用户在问答里问到的全网数据**——包括其他单位的资产、告警、合规结果。
 * 这是产品里唯一一处"按自然语言取任意终端数据"的入口，必须与页面同权。
 */
@Configuration
public class RestTemplateConfig {

    @Value("${xdr.http.connect-timeout-ms:2000}")
    private int connectTimeoutMs;

    @Value("${xdr.http.read-timeout-ms:8000}")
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
