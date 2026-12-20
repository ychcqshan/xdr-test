package com.xdr.common.datascope;

import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.lang.NonNull;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.util.List;

/**
 * 服务间调用透传用户身份头。
 *
 * <h3>为什么必须有这一层</h3>
 * 数据范围的裁剪依赖网关注入的 {@code X-User-*} 头（见 {@link DataScope#current()}）。
 * 但服务间用 RestTemplate 互调时，请求是由服务自己发起的，**不经过网关**，
 * 这些头不会自动带过去。而 {@link DataScope#current()} 在取不到请求上下文时
 * 返回 {@link DataScope#unrestricted()}（这是为避免内部定时任务被误裁空的兜底），
 * 两者叠加的后果是：
 * <pre>
 * 三级单位用户 → 网关(注入 X-User-Unit1..3) → asset-service(正确裁剪)
 *                                          → threat-service(无头，取到 unrestricted，返回全网告警)
 * </pre>
 * 页面主体是裁剪过的，但聚合数字、跨服务拼装的明细是全网的——**这种越权最难被发现**，
 * 因为用户看到的列表是对的不报错，只是统计口径悄悄扩大了。
 *
 * <h3>为什么不改成"取不到头就拒绝"</h3>
 * 服务里确实存在没有用户上下文的合法场景：探针上报（走 AGENT 令牌）、
 * 定时任务、启动预热。把这些一并拒掉会导致采集链路直接中断。
 * 因此保留 {@code unrestricted} 兜底，改为**在发起调用时主动把头带上**——
 * 有上下文就透传，没有就保持原状，风险面收窄到"服务自己发起的后台调用"，
 * 那是可信的内部行为。
 *
 * <h3>只透传身份，不透传令牌</h3>
 * 不复制 {@code Authorization}：下游服务没有验签密钥与黑名单，
 * 复制过去只是把它变成一个"看起来已认证"的摆设。这里只传已由网关验签过的
 * 可信头，且下游对这些头不做二次信任判断。
 */
@Slf4j
public class DataScopeHeaderInterceptor implements ClientHttpRequestInterceptor {

    /** 与网关 {@code JwtAuthFilter} 注入的头保持一致 */
    public static final List<String> IDENTITY_HEADERS = DataScopeHeaders.ALL;

    @Override
    public @NonNull ClientHttpResponse intercept(@NonNull HttpRequest request,
            @NonNull byte[] body,
            @NonNull ClientHttpRequestExecution execution) throws IOException {

        ServletRequestAttributes attrs =
                (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
        if (attrs != null) {
            HttpServletRequest req = attrs.getRequest();
            if (req != null) {
                for (String name : IDENTITY_HEADERS) {
                    // 上游存的是编码形态，先解码成明文再写：
                    // 直接透传编码串会让下游收到二次编码（%25E6%259F%2590），
                    // 解码后仍是乱码；而重新编码保证下游拿到的形态与网关直写时完全一致。
                    String value = DataScopeHeaders.decode(req.getHeader(name));
                    // 先移除再写：RestTemplate 可能复用了带旧头的请求对象
                    if (value != null && !value.isBlank()) {
                        request.getHeaders().set(name, DataScopeHeaders.encode(value));
                    } else {
                        request.getHeaders().remove(name);
                    }
                }
            }
        }
        return execution.execute(request, body);
    }
}
