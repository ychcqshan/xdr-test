package com.xdr.asset.config;

import com.xdr.common.datascope.DataScopeHeaderInterceptor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

/**
 * 服务间调用（baseline / threat / policy）的 HTTP 客户端。
 * <p>
 * 必须设置超时：{@code new RestTemplate()} 用的是默认的 JDK URLConnection，
 * 连接与读都没有上限。某个下游服务卡住（GC 停顿、慢 SQL、容器假死）时，
 * 调用线程会一直挂在那里，请求线程池很快被占满，本服务随之不可用——
 * 一个下游故障会被放大成全链路雪崩。
 * <p>
 * 取值依据：本服务对下游的调用都在库内小范围查询，正常耗时 &lt; 1s。
 * 连接 2s 覆盖一次 TCP 握手 + 容器网络转发的最坏情况；
 * 读 5s 留出 5 倍余量，超过就按"下游不可用"处理并走降级分支，
 * 比无限等待更符合可用性优先的取舍。
 * <p>
 * 必须注册 {@link DataScopeHeaderInterceptor}：否则下游服务取不到用户身份头，
 * 会把 {@code DataScope} 判成"不受限"，导致跨服务拼装出来的数据越过组织边界。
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
