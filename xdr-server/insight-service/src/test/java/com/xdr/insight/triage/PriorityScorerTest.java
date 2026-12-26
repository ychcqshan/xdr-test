package com.xdr.insight.triage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 优先级打分测试。
 *
 * <p>这些断言锁的不是"分数等于几"，而是几条**业务底线**：
 * 排序必须把该看的排前面，自动关闭必须真的安全。
 * 具体分值会随权重调整，但底线不能变——所以下面用相对比较（大于/小于）
 * 而不是硬编码绝对值的地方居多。
 */
class PriorityScorerTest {

    private static PriorityScorer.Features f() {
        PriorityScorer.Features x = new PriorityScorer.Features();
        x.severity = null;
        x.pendingAlerts = 0;
        x.repeatBatches = 0;
        x.tacticCount = 0;
        x.suspiciousFindings = 0;
        x.affectedHosts = 1;
        x.hoursSinceLastSeen = 100;
        x.hasTelemetry = true;
        x.externallyExposed = false;
        return x;
    }

    // ========== 排序底线 ==========

    @Test
    void criticalOutranksHighAndMedium() {
        PriorityScorer.Features c = f();
        c.severity = "CRITICAL";
        PriorityScorer.Features h = f();
        h.severity = "HIGH";
        PriorityScorer.Features m = f();
        m.severity = "MEDIUM";

        assertTrue(PriorityScorer.score(c) > PriorityScorer.score(h),
                "CRITICAL 必须排在 HIGH 之前");
        assertTrue(PriorityScorer.score(h) > PriorityScorer.score(m),
                "HIGH 必须排在 MEDIUM 之前");
    }

    @Test
    void repeatedLowSeverityOutranksSingleLowSeverity() {
        // 这条是真实教训：每小时重复报的"低危"最容易被人工忽略，
        // 但它说明问题持续存在、一直没被处置，必须往前提。
        PriorityScorer.Features once = f();
        once.severity = "LOW";
        once.repeatBatches = 1;

        PriorityScorer.Features hourly = f();
        hourly.severity = "LOW";
        hourly.repeatBatches = 24;

        assertTrue(PriorityScorer.score(hourly) > PriorityScorer.score(once),
                "重复 24 次必须排在只出现 1 次之前");
    }

    @Test
    void missingTelemetryRaisesPriority() {
        // 数据缺失不是"没事"，是"无从判断"。盲区里的风险最危险。
        PriorityScorer.Features has = f();
        has.hoursSinceLastSeen = 1;
        PriorityScorer.Features none = f();
        none.hasTelemetry = false;
        none.hoursSinceLastSeen = 1;

        assertTrue(PriorityScorer.score(none) > PriorityScorer.score(has),
                "遥测缺失必须比数据正常更靠前");
    }

    @Test
    void staleItemSinks() {
        PriorityScorer.Features fresh = f();
        fresh.hoursSinceLastSeen = 1;
        PriorityScorer.Features stale = f();
        stale.hoursSinceLastSeen = 200;

        assertTrue(PriorityScorer.score(fresh) > PriorityScorer.score(stale),
                "刚发生过的必须比 8 天前的更靠前");
    }

    // ========== 自动关闭的安全边界（最重要） ==========

    @Test
    void autoCloseOnlyWhenNothingSignalsRisk() {
        PriorityScorer.Features clean = f();
        clean.severity = "LOW";
        clean.hoursSinceLastSeen = 200;
        assertTrue(PriorityScorer.autoClosable(clean), "无任何风险信号的低危项可自动关闭");
    }

    @Test
    void autoCloseForbiddenWhenHighSeverityEvenIfScoreLow() {
        // 关键防线：即使总分不高，只要有 HIGH/CRITICAL 就不许自动关闭。
        // 否则一条"分数低但确实是高危"的告警会被机器悄悄关掉——这是最坏的结果。
        PriorityScorer.Features high = f();
        high.severity = "HIGH";
        high.hoursSinceLastSeen = 200;
        assertFalse(PriorityScorer.autoClosable(high), "HIGH 等级禁止自动关闭");

        PriorityScorer.Features critical = f();
        critical.severity = "CRITICAL";
        assertFalse(PriorityScorer.autoClosable(critical), "CRITICAL 等级禁止自动关闭");
    }

    @Test
    void autoCloseForbiddenWhenRepeated() {
        PriorityScorer.Features rep = f();
        rep.severity = "LOW";
        rep.repeatBatches = 3;
        assertFalse(PriorityScorer.autoClosable(rep),
                "重复出现的项禁止自动关闭：反复发生说明没被真正解决");
    }

    @Test
    void autoCloseForbiddenWhenAttackTacticsHit() {
        PriorityScorer.Features t = f();
        t.severity = "LOW";
        t.tacticCount = 1;
        assertFalse(PriorityScorer.autoClosable(t), "命中 ATT&CK 手法禁止自动关闭");
    }

    @Test
    void autoCloseForbiddenWhenForensicFindingsExist() {
        PriorityScorer.Features f2 = f();
        f2.severity = "LOW";
        f2.suspiciousFindings = 1;
        assertFalse(PriorityScorer.autoClosable(f2),
                "取证发现可疑项禁止自动关闭：证据比信号更可信");
    }

    @Test
    void autoCloseForbiddenWhenMultipleHostsAffected() {
        PriorityScorer.Features f3 = f();
        f3.severity = "LOW";
        f3.affectedHosts = 3;
        assertFalse(PriorityScorer.autoClosable(f3),
                "涉及多台终端禁止自动关闭：可能已横向移动");
    }

    // ========== 可解释性 ==========

    @Test
    void breakdownExplainsEveryPoint() {
        PriorityScorer.Features x = f();
        x.severity = "CRITICAL";
        x.repeatBatches = 5;
        x.tacticCount = 3;
        x.hasTelemetry = false;

        var parts = PriorityScorer.breakdown(x);
        assertFalse(parts.isEmpty(), "打分必须给出依据");

        // 明细分值之和必须等于总分，否则"解释"和"结果"对不上，
        // 用户会认为这个排序在骗人。
        int sum = parts.stream().mapToInt(PriorityScorer.Part::points).sum();
        assertEquals(PriorityScorer.score(x), Math.min(100, sum),
                "明细之和必须等于总分");

        // 每条依据都要有非空说明
        parts.forEach(p -> assertFalse(p.reason().isBlank(), "每条依据都要有文字说明"));
    }

    @Test
    void scoreIsBounded() {
        // 极端输入不能越界：前端按 0-100 渲染进度条，越界会画出界
        PriorityScorer.Features max = f();
        max.severity = "CRITICAL";
        max.repeatBatches = 999;
        max.tacticCount = 99;
        max.suspiciousFindings = 999;
        max.affectedHosts = 999;
        max.externallyExposed = true;
        max.hasTelemetry = false;
        max.hoursSinceLastSeen = 0;
        int s = PriorityScorer.score(max);
        assertTrue(s >= 0 && s <= 100, "分数必须在 0-100 之间，实际 " + s);
    }

    @Test
    void riskLevelMappingIsStable() {
        assertEquals("CRITICAL", PriorityScorer.riskLevel(70));
        assertEquals("HIGH", PriorityScorer.riskLevel(45));
        assertEquals("MEDIUM", PriorityScorer.riskLevel(20));
        assertEquals("LOW", PriorityScorer.riskLevel(19));
    }
}
