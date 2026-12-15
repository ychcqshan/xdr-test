package com.xdr.insight.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

@Configuration
public class RestTemplateConfig {

    /**
     * 读超时 8s：智能问答要在数秒内出结论，某个下游服务挂住时不能把整条回答链路拖死
     * （超时会转成"该项未取到"写进依据）。
     * <p>
     * 为什么从 5s 提到 8s：asset.beacon 的外联聚合要在库内扫 JSON 明细，
     * 72 小时窗口实测 3~6s，卡在 5s 上会被误判成"资产服务无响应"——
     * 取数其实成功了，只是慢了几秒。其余接口都在 1s 内，放宽不影响正常链路。
     */
    @Bean
    public RestTemplate restTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(2000);
        factory.setReadTimeout(8000);
        return new RestTemplate(factory);
    }
}
