package com.xdr.common.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IpAddresses 判定测试。
 *
 * <p>重点锁住两条边界：
 * <ul>
 *   <li>APIPA 必须与"没上报"区分开——后者返回 false，前者返回 true；</li>
 *   <li>{@code describeProblem} 对正常地址返回 null 而不是空串，
 *       调用方靠"有没有值"决定是否渲染提示。</li>
 * </ul>
 */
class IpAddressesTest {

    @Test
    void apipaIsDetected() {
        // 现场真实值
        assertTrue(IpAddresses.isApipa("169.254.131.237"));
        assertTrue(IpAddresses.isApipa("169.254.0.1"));
        assertTrue(IpAddresses.isApipa("169.254.255.255"));
        // 带空格也要能识别（上游可能不 trim）
        assertTrue(IpAddresses.isApipa(" 169.254.131.237 "));
    }

    @Test
    void apipaLookalikesAreNotApipa() {
        // 链路本地段之外的相近值不应误判
        assertFalse(IpAddresses.isApipa("169.255.1.1"));
        assertFalse(IpAddresses.isApipa("169.253.1.1"));
        assertFalse(IpAddresses.isApipa("10.169.254.1"));
        assertFalse(IpAddresses.isApipa("192.168.1.50"));
    }

    @Test
    void missingValueIsNotApipa() {
        // "没上报"与"上报了不可路由地址"是两件不同的事，不能混判
        assertFalse(IpAddresses.isApipa(null));
        assertFalse(IpAddresses.isApipa(""));
        assertFalse(IpAddresses.isApipa("   "));
        assertFalse(IpAddresses.isApipa("-"));
    }

    @Test
    void loopbackIsDetected() {
        assertTrue(IpAddresses.isLoopback("127.0.0.1"));
        assertTrue(IpAddresses.isLoopback("127.1.2.3"));
        assertFalse(IpAddresses.isLoopback("192.168.1.50"));
        assertFalse(IpAddresses.isLoopback(null));
    }

    @Test
    void unspecifiedIsDetected() {
        assertTrue(IpAddresses.isUnspecified("0.0.0.0"));
        assertFalse(IpAddresses.isUnspecified("0.0.0.1"));
        assertFalse(IpAddresses.isUnspecified(null));
    }

    @Test
    void unroutableCoversAllThree() {
        assertTrue(IpAddresses.isUnroutable("169.254.131.237"));
        assertTrue(IpAddresses.isUnroutable("127.0.0.1"));
        assertTrue(IpAddresses.isUnroutable("0.0.0.0"));
        // 正常内网/公网地址都不算
        assertTrue(!IpAddresses.isUnroutable("192.168.1.50"));
        assertTrue(!IpAddresses.isUnroutable("10.0.0.17"));
        assertTrue(!IpAddresses.isUnroutable("203.0.113.9"));
        // 没上报不属于"不可路由"
        assertTrue(!IpAddresses.isUnroutable(null));
    }

    @Test
    void describeProblemReturnsNullForHealthy() {
        assertNull(IpAddresses.describeProblem("192.168.1.50"));
        assertNull(IpAddresses.describeProblem("10.0.0.17"));
        // 没上报时也不该报"地址异常"——那是另一类问题
        assertNull(IpAddresses.describeProblem(null));
        assertNull(IpAddresses.describeProblem(""));
        assertNull(IpAddresses.describeProblem("-"));
    }

    @Test
    void describeProblemGivesActionableText() {
        String apipaMsg = IpAddresses.describeProblem("169.254.131.237");
        assertTrue(apipaMsg != null && !apipaMsg.isBlank());
        // 文案要能指导运维动作，不能只写"地址异常"
        assertTrue(apipaMsg.contains("DHCP") || apipaMsg.contains("IP"));

        String loopMsg = IpAddresses.describeProblem("127.0.0.1");
        assertTrue(loopMsg != null && !loopMsg.isBlank());

        String zeroMsg = IpAddresses.describeProblem("0.0.0.0");
        assertTrue(zeroMsg != null && !zeroMsg.isBlank());
    }

    @Test
    void normalAddressesCarryNoProblem() {
        // 确保不会对常见内网地址误报
        String[] healthy = {
                "192.168.1.1", "10.129.182.33", "172.16.0.5",
                "172.31.208.1", "203.0.113.9", "8.8.8.8"
        };
        for (String ip : healthy) {
            assertNull(IpAddresses.describeProblem(ip), "不应误报：" + ip);
        }
    }
}
