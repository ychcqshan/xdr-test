package com.xdr.common.util;

import java.util.regex.Pattern;

/**
 * IP 地址语义判定：区分"真正可用于访问的地址"与"不可路由的占位地址"。
 *
 * <p>背景：2026-12-23 现场发现探针上报的 ipAddress 是 {@code 169.254.131.237}（APIPA）。
 * 探针侧根因已修（{@code agent/core/netinfo.py} 与 {@code xdr-agent-go/platform.go}
 * 改为路由出口法 + 打分法），但服务端原先无条件信任上报值，历史脏数据会一直留在
 * 资产台账里，且旧版本探针继续上线还会继续写。
 *
 * <p>这里的判定用于"标记"而不是"丢弃"：APIPA 说明链路层通了但 DHCP 没给租约，
 * 是有效的现场诊断信息，运维需要看到它；直接把值清空反而掩盖问题。所以服务端
 * 保留原值，只在展示与筛选时能识别出这是异常地址。
 *
 * <p>常见不可路由地址：
 * <ul>
 *   <li>APIPA {@code 169.254.0.0/16} —— DHCP 失败时的自动私有地址</li>
 *   <li>回环 {@code 127.0.0.0/8}</li>
 *   <li>{@code 0.0.0.0} —— 未配置</li>
 * </ul>
 */
public final class IpAddresses {

    /** 形如 169.254.x.x */
    private static final Pattern APIPA = Pattern.compile("^169\\.254\\.\\d{1,3}\\.\\d{1,3}$");

    /** 形如 127.x.x.x */
    private static final Pattern LOOPBACK = Pattern.compile("^127\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$");

    private IpAddresses() {
    }

    /**
     * 是否为 DHCP 失败时的自动私有地址（169.254.0.0/16）。
     *
     * <p>注意：{@code null}、空串、{@code "-"} 一律返回 {@code false}——它们表示
     * "没上报"，与"上报了一个不可路由地址"是两件不同的事，不能混为一谈。
     */
    public static boolean isApipa(String ip) {
        return ip != null && APIPA.matcher(ip.trim()).matches();
    }

    /** 是否为回环地址（127.0.0.0/8）。 */
    public static boolean isLoopback(String ip) {
        return ip != null && LOOPBACK.matcher(ip.trim()).matches();
    }

    /** 是否为全零地址（未配置）。 */
    public static boolean isUnspecified(String ip) {
        return ip != null && "0.0.0.0".equals(ip.trim());
    }

    /**
     * 是否是不可用于外部访问的地址（APIPA / 回环 / 全零）。
     *
     * <p>调用方通常用它决定"是否在界面上提示该地址异常"，而不是丢弃数据。
     */
    public static boolean isUnroutable(String ip) {
        return isApipa(ip) || isLoopback(ip) || isUnspecified(ip);
    }

    /**
     * 给界面用的地址状态描述：正常返回 {@code null}，异常返回一句可直接展示的提示。
     *
     * <p>返回 {@code null} 而不是空串，是为了让调用方能用"有没有值"直接决定要不要渲染提示。
     */
    public static String describeProblem(String ip) {
        if (ip == null || ip.isBlank() || "-".equals(ip.trim())) {
            return null;
        }
        if (isApipa(ip)) {
            return "该终端未获取到有效 IP（169.254 段为 DHCP 失败后的自动地址），请检查网线与 DHCP 服务";
        }
        if (isLoopback(ip)) {
            return "上报的是本机回环地址，探针未识别到可用网卡";
        }
        if (isUnspecified(ip)) {
            return "上报的是 0.0.0.0，网卡未配置地址";
        }
        return null;
    }
}
