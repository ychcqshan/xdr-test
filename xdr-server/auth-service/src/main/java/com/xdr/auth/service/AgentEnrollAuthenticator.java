package com.xdr.auth.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 探针注册凭证校验。
 *
 * <h3>为什么需要它</h3>
 * 注册接口必须在网关白名单里（探针首次运行没有令牌），因此它是**唯一一个匿名可写的入口**。
 * 此前只校验 agentId 的格式正则，随后直接签发 30 天 AGENT 令牌，等于：
 * 任何能访问 8000 端口的人，提交 <code>{"agentId":"AGENT-DEADBEEF1234"}</code>
 * 就能拿到一个合法身份，然后向事件接口持续写入伪造数据。
 * <p>
 * 对本产品而言，真正的风险不是"读走数据"，而是**写数据投毒**：
 * 伪造高危告警可以淹没真实告警、占满处置队列；伪造资产记录可以污染监管报表。
 * 一个以"合规交付物"为卖点的系统，被污染的数字比没有数字更危险。
 *
 * <h3>三种状态（fail-closed）</h3>
 * <ol>
 *   <li>配置了 {@code xdr.agent.enroll-secret}：强制校验请求头 {@code X-Enroll-Secret}，
 *       用常量时间比较避免时序侧信道。</li>
 *   <li>未配置且显式打开 {@code allow-unauthenticated-register}：放行并打 WARN，
 *       仅用于内网隔离的自测环境。默认关闭。</li>
 *   <li>未配置且未显式放行：**拒绝注册**。默认走这一条——宁可让运维在部署时
 *       被明确挡住去配一个密钥，也不要默认开着后门等人发现。</li>
 * </ol>
 *
 * <h3>残留风险（必须如实记录）</h3>
 * 这是**共享密钥**模型：持有密钥的任何主机仍可冒充任意 agentId 注册，
 * 覆盖他人数据。彻底解决需要"每台终端一个一次性引导令牌"（由管理端生成、
 * 有限次数、绑定主机指纹），那需要一个终端分发流程，不在本次范围内。
 * 共享密钥把攻击面从"任何人"缩小到"拿到配置包的人"，是当前成本下的合理台阶。
 */
@Slf4j
@Component
public class AgentEnrollAuthenticator {

    /** 密钥最短长度：低于此长度可被字典枚举，等于没配 */
    private static final int MIN_SECRET_LENGTH = 16;

    private final String enrollSecret;

    private final boolean allowUnauthenticated;

    public AgentEnrollAuthenticator(
            @Value("${xdr.agent.enroll-secret:}") String enrollSecret,
            @Value("${xdr.agent.allow-unauthenticated-register:false}") boolean allowUnauthenticated) {
        this.enrollSecret = enrollSecret == null ? "" : enrollSecret.trim();
        this.allowUnauthenticated = allowUnauthenticated;

        if (this.enrollSecret.isEmpty()) {
            if (allowUnauthenticated) {
                log.warn("探针注册未启用凭证校验（allow-unauthenticated-register=true）："
                        + "任何能访问本服务的主机均可注册并写入数据，仅限内网隔离的自测环境使用");
            } else {
                log.warn("探针注册未配置凭证（xdr.agent.enroll-secret 为空），注册将全部被拒绝。"
                        + "部署时必须设置环境变量 XDR_ENROLL_SECRET，并与探针 config.yaml 的 "
                        + "server.enroll_secret 保持一致");
            }
        } else if (this.enrollSecret.length() < MIN_SECRET_LENGTH) {
            log.error("探针注册密钥长度仅 {} 字符，低于建议下限 {}：短密钥可被字典枚举，"
                    + "建议改用 openssl rand -hex 24 生成", this.enrollSecret.length(), MIN_SECRET_LENGTH);
        }
    }

    /**
     * @param provided 请求头里的密钥，可为 null
     * @return 是否允许注册
     */
    public boolean authenticate(String provided) {
        if (enrollSecret.isEmpty()) {
            return allowUnauthenticated;
        }
        if (provided == null || provided.isBlank()) {
            return false;
        }
        // 常量时间比较：普通 equals 会在首个不同字节处提前返回，
        // 攻击者可通过响应耗时逐字节猜出密钥。密钥校验必须走这一步。
        return MessageDigest.isEqual(
                enrollSecret.getBytes(StandardCharsets.UTF_8),
                provided.trim().getBytes(StandardCharsets.UTF_8));
    }

    /** 是否处于"完全未启用校验"的状态，供控制器返回更准确的错误提示 */
    public boolean isUnconfigured() {
        return enrollSecret.isEmpty();
    }
}
