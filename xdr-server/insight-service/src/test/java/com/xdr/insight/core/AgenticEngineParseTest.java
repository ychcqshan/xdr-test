package com.xdr.insight.core;

import com.xdr.insight.dto.Hypothesis;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 研判解析逻辑测试。
 *
 * <p>这些函数决定"回答长什么样"，一旦判错，用户看到的就是错误标签，
 * 所以每条都用真实出现过的输出做样本 —— 样本本身来自线上实测，
 * 不是我自己编的理想格式。
 */
class AgenticEngineParseTest {

    private final AgenticEngine engine = new EngineUnderTest();

    /**
     * 只测纯解析函数，不启动 Spring。
     * 这些方法不碰配置、不碰网络、不碰数据库，用 null 依赖构造即可。
     */
    private static class EngineUnderTest extends AgenticEngine {
        EngineUnderTest() {
            super(null, null, null, null);
        }
    }

    // ========== verdict 识别 ==========

    @Test
    void verdictIsNeedInfoWhenEvidenceInsufficient() {
        // 线上真实出现过的一句（旧版会答"高度疑似失陷"，新版要求诚实地答这个）
        assertEquals("NEED_INFO", engine.verdictOf("证据不足，无法判定该主机是否失陷"));
        assertEquals("NEED_INFO", engine.verdictOf("资产库未匹配到该终端，无法定性"));
        assertEquals("NEED_INFO", engine.verdictOf("采集数据缺失，不能定性"));
    }

    @Test
    void needInfoWinsOverTruePositiveWhenBothWordsAppear() {
        // 这是最容易判错的一种：句子里同时有"无法判定"和"失陷"。
        // 如果先判 TRUE_POSITIVE，这条就会被标成"真实威胁"——把"没查到"说成"有事"，
        // 是安全产品里最不能犯的错。所以顺序必须是 NEED_INFO 优先。
        String s = "证据不足，无法判定是否为真实威胁失陷";
        assertEquals("NEED_INFO", engine.verdictOf(s));
    }

    @Test
    void verdictIsTruePositiveForRealThreat() {
        assertEquals("TRUE_POSITIVE", engine.verdictOf("判定为真实威胁：该主机存在持久化后门"));
        assertEquals("TRUE_POSITIVE", engine.verdictOf("该终端已被入侵，存在横向移动痕迹"));
    }

    @Test
    void verdictIsFalsePositiveWhenHarmless() {
        assertEquals("FALSE_POSITIVE", engine.verdictOf("判定为误报：该进程是系统自带更新组件"));
        assertEquals("FALSE_POSITIVE", engine.verdictOf("未发现异常，该外联属正常业务"));
    }

    @Test
    void verdictIsNullWhenNoJudgement() {
        // 快速查询类问题不该被硬套一个研判结论
        assertNull(engine.verdictOf("全网共 142 条告警"));
        assertNull(engine.verdictOf(""));
        assertNull(engine.verdictOf(null));
    }

    @Test
    void verdictLabelIsChinese() {
        assertEquals("真实威胁", engine.verdictLabel("TRUE_POSITIVE"));
        assertEquals("误报", engine.verdictLabel("FALSE_POSITIVE"));
        assertEquals("证据不足", engine.verdictLabel("NEED_INFO"));
        assertNull(engine.verdictLabel(null));
    }

    // ========== 假设链解析 ==========

    @Test
    void hypothesesAreParsedWithStatus() {
        String text = """
                **结论**
                判定为真实威胁

                **假设检验**
                - 假设：该 cron 任务是攻击者投放的持久化后门 ｜ 结果：支持 ｜ 依据：取证快照显示 190 条 cron，其中 3 条指向 /tmp 下可执行文件
                - 假设：该内核模块是正常驱动 ｜ 结果：否定 ｜ 依据：16 个模块签名校验均失败
                - 假设：存在对外 C2 心跳 ｜ 结果：无法验证 ｜ 依据：DNS 事件近 12 小时为 0，不可观测

                **建议动作**
                """;
        List<Hypothesis> hyps = engine.hypothesesOf(text);
        assertEquals(3, hyps.size());

        assertEquals("SUPPORTED", hyps.get(0).getStatus());
        assertTrue(hyps.get(0).getStatement().contains("cron"));
        assertTrue(hyps.get(0).getEvidence().contains("190 条 cron"));

        // 被否定的假设同样要保留：它是排除法的证据
        assertEquals("REFUTED", hyps.get(1).getStatus());

        // 数据不足必须如实标 UNVERIFIABLE，不能装作验证过
        assertEquals("UNVERIFIABLE", hyps.get(2).getStatus());
    }

    @Test
    void hypothesesEmptyWhenSectionMissing() {
        // 没有这一节时返回空列表，而不是 null —— 调用方可以直接遍历
        assertTrue(engine.hypothesesOf("**结论**\n全网 142 条告警").isEmpty());
        assertTrue(engine.hypothesesOf(null).isEmpty());
        assertTrue(engine.hypothesesOf("").isEmpty());
    }

    @Test
    void malformedHypothesisLineIsSkippedNotGuessed() {
        // 格式对不上就跳过。宁可少一条假设，也不要编一条出来。
        String text = """
                **假设检验**
                - 这行完全不符合格式，只是在说话
                - 假设：某假设 ｜ 结果：支持 ｜ 依据：某证据
                """;
        List<Hypothesis> hyps = engine.hypothesesOf(text);
        assertEquals(1, hyps.size());
        assertEquals("某假设", hyps.get(0).getStatement());
    }

    // ========== 输出形态分诊 ==========

    @Test
    void shapeIsTrendForTrendQuestions() {
        assertEquals("TREND", engine.shapeOf("分析一下最近一周的告警趋势", false));
        assertEquals("TREND", engine.shapeOf("这周比上周涨了还是跌了", false));
    }

    @Test
    void shapeIsSingleHostForRiskQuestions() {
        assertEquals("SINGLE_HOST", engine.shapeOf("这台机器有没有风险", false));
        assertEquals("SINGLE_HOST", engine.shapeOf("帮我研判一下是否失陷", false));
        // 有绑定终端时一律按单机研判处理
        assertEquals("SINGLE_HOST", engine.shapeOf("看看情况", true));
    }

    @Test
    void shapeIsQuickFactForCountQuestions() {
        assertEquals("QUICK_FACT", engine.shapeOf("一共有多少台终端", false));
        assertEquals("QUICK_FACT", engine.shapeOf("这台机器是否在线", false));
    }

    @Test
    void shapeIsCompareForComparison() {
        assertEquals("COMPARE", engine.shapeOf("对比一下这两台机器的差异", false));
        assertEquals("COMPARE", engine.shapeOf("哪个部门告警最多，排个名", false));
    }

    /**
     * 分诊顺序的回归测试：趋势问题里常带"分析"二字，
     * 如果先判 SINGLE_HOST 就会把趋势问题当单机研判，
     * 输出结构全错。这条锁住"趋势优先于研判"的顺序。
     */
    @Test
    void trendBeatsAnalysisKeyword() {
        assertEquals("TREND", engine.shapeOf("帮我分析一下最近的告警趋势", false));
    }
}
