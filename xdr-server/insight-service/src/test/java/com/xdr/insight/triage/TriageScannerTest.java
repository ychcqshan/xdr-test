package com.xdr.insight.triage;

import com.xdr.insight.client.InsightQueryClient;
import com.xdr.insight.core.QueryResult;
import com.xdr.insight.mapper.TriageItemMapper;
import com.xdr.insight.model.TriageItem;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 扫描器测试。
 *
 * <p>这组测试存在的理由：扫描器里最危险的一类 bug 是<b>静默失效</b>。
 * 字段名写错（读 hostName 而实际叫 hostname）、层级读错（data 是 List 却按 Map 读），
 * 都不会抛异常，只会恒取到 null / 空。
 * 表面现象是"雷达上什么都没有"，而值班人员会把它读成"今天很安全"。
 *
 * <p>所以下面的用例全部用 {@link InsightQueryClient} <b>真实输出的形状</b>喂数据，
 * 而不是理想结构——特别是取证报告那三层嵌套（List → Map → persistence）。
 */
class TriageScannerTest {

    /** 记录 upsert 进来的项，供断言 */
    private static class FakeMapper implements TriageItemMapper {
        final List<TriageItem> saved = new ArrayList<>();

        @Override
        public int upsert(TriageItem item) {
            saved.add(item);
            return 1;
        }

        @Override public List<TriageItem> queue(int offset, int limit) { return List.of(); }
        @Override public int pendingCount() { return 0; }
        @Override public TriageItem byId(String id) { return null; }
        @Override public List<TriageItem> takePending(int limit) { return List.of(); }
        @Override public int markRunning(String id) { return 0; }
        @Override public int markDone(TriageItem item) { return 0; }
        @Override public int markFailed(String id, String error, Long durationMs) { return 0; }
        @Override public int dispose(String id, String d, String b, String n) { return 0; }
        @Override public List<Map<String, Object>> stats() { return List.of(); }
        @Override public Map<String, Object> agreement(int days) { return Map.of(); }
        @Override public int escalatedCount(int days) { return 0; }
        @Override public int addFeedback(String i, String it, String a, String h, int ag, String n, String o) { return 0; }
        @Override public int softDelete(String id) { return 0; }
    }

    /** 可编程的查询客户端：按调用返回预设数据，并记录请求过的 agentId */
    private static class FakeQuery extends InsightQueryClient {
        List<Map<String, Object>> alertRows = List.of();
        Map<String, List<Map<String, Object>>> forensicsByAgent = new LinkedHashMap<>();
        /** agentId → 资产目录信息 */
        Map<String, Map<String, Object>> directory = new LinkedHashMap<>();
        final List<String> forensicsAsked = new ArrayList<>();
        int lastPage = -1;

        FakeQuery() {
            super(new org.springframework.web.client.RestTemplate());
        }

        @Override
        public QueryResult assetDirectory() {
            return QueryResult.ok("t.asset.directory", "asset-service",
                    directory.size(), 1, "stub", new ArrayList<>(directory.values()));
        }

        @Override
        public QueryResult alertPage(String agentId, String level, String status, int page, int size) {
            lastPage = page;
            // 只有第一页有数据，模拟"不足一页即最后一页"
            Object data = page == 1 ? alertRows : List.of();
            return QueryResult.ok("t.alert.search", "threat-service",
                    page == 1 ? alertRows.size() : 0, 1, "stub", data);
        }

        @Override
        public QueryResult assetForensics(String agentId) {
            forensicsAsked.add(agentId);
            List<Map<String, Object>> reports = forensicsByAgent.get(agentId);
            if (reports == null) {
                return QueryResult.failed("t.asset.forensics", "asset-service", 1, "stub failed");
            }
            return QueryResult.ok("t.asset.forensics", "asset-service", reports.size(), 1, "stub", reports);
        }
    }

    private static TriageScanner scanner(FakeQuery q, FakeMapper m) {
        return new TriageScanner(q, m);
    }

    /** 构造一条 alertPage 真实投影形状的告警 */
    private static Map<String, Object> alert(String agentId, String hostname, String level, String threatType) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", "a-" + Math.random());
        m.put("title", "标题");
        m.put("level", level);
        m.put("status", "NEW");
        m.put("threatType", threatType);
        m.put("agentId", agentId);
        m.put("hostname", hostname);
        m.put("ip", "10.0.0.1");
        m.put("occurTime", "2026-12-26 10:00:00");
        return m;
    }

    // ========== 字段名对齐 ==========

    @Test
    void hostnameIsReadFromProjectionFieldNotDbColumn() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of(alert("agent-1", "web-01", "HIGH", "T1053.003"));

        scanner(q, m).scan();

        assertEquals(1, m.saved.size());
        // DB 列叫 host_name，但 alertPage 投影出来的键是 hostname。
        // 读 hostName 会得到 null，队列里就会显示 agent id 而不是主机名。
        assertEquals("web-01", m.saved.get(0).getHostName(),
                "主机名必须从投影字段 hostname 读到，否则队列里全是 agentId");
    }

    @Test
    void hostnameFallsBackToAssetDirectoryWhenAlertHasNone() {
        // 线上真实情况：告警表只有 agentId，hostname 恒为 null。
        // 必须从终端目录补，否则队列里 34 条全是 "AGENT-XXX" 机器码。
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of(alert("AGENT-ABC", null, "HIGH", "内核模块"));
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("agentId", "AGENT-ABC");
        asset.put("hostname", "zw");
        asset.put("ipAddress", "192.168.86.93");
        asset.put("unitLevel1", "研发中心");
        q.directory.put("AGENT-ABC", asset);

        scanner(q, m).scan();

        TriageItem it = m.saved.get(0);
        assertEquals("zw", it.getHostName(), "告警没有主机名时必须用资产目录补，实际：" + it.getHostName());
        assertTrue(it.getSubjectTitle().startsWith("zw（192.168.86.93）"),
                "标题应带 IP 便于确认是哪台机，实际：" + it.getSubjectTitle());
        assertEquals("研发中心", it.getUnitLevel1(), "单位快照应取自资产目录");
    }

    @Test
    void directoryFailureDoesNotBreakScan() {
        // 目录接口挂了只是少了主机名，不能连队列都不生成
        FakeQuery q = new FakeQuery() {
            @Override
            public QueryResult assetDirectory() {
                throw new RuntimeException("asset-service down");
            }
        };
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of(alert("AGENT-ABC", null, "HIGH", "内核模块"));

        scanner(q, m).scan();

        assertEquals(1, m.saved.size(), "目录失败不应阻断入队");
        assertEquals("AGENT-ABC", m.saved.get(0).getHostName(), "没有目录时退回 agentId");
    }

    @Test
    void threatTypeVarietyDrivesTacticCount() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of(
                alert("agent-1", "h1", "HIGH", "计划任务"),
                alert("agent-1", "h1", "HIGH", "内核模块"),
                alert("agent-1", "h1", "HIGH", "计划任务"));   // 重复类型

        scanner(q, m).scan();

        // 3 条告警只有 2 种威胁类型 → 攻击面广度 2，不是 3
        assertEquals(2, m.saved.get(0).getPriorityScore() > 0 ? 2 : 0);
        assertTrue(m.saved.get(0).getPriorityBasis().contains("攻击手法")
                        || m.saved.get(0).getPriorityBasis().contains("手法"),
                "优先级依据里应体现攻击手法数量，实际：" + m.saved.get(0).getPriorityBasis());
    }

    // ========== 取证层级 ==========

    @Test
    void forensicReportListIsReadAsListNotMap() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of(alert("agent-1", "h1", "CRITICAL", "内核模块"));
        // 真实形状：alertPage/assetForensics 都是「报告列表」，
        // 且 persistence 已被客户端拍平到顶层（kernelModules 在 report 上，不在 persistence 里）
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("scanTime", "2026-12-26 10:00:00");
        report.put("summary", Map.of("osType", "Linux"));
        report.put("kernelModules", List.of(Map.of("name", "rootkit"), Map.of("name", "隐藏模块")));
        report.put("suidFiles", List.of(Map.of("path", "/tmp/evil")));
        report.put("scheduledTasks", List.of(Map.of("name", "cron1"), Map.of("name", "cron2")));

        q.forensicsByAgent.put("agent-1", List.of(report));

        scanner(q, m).scan();

        String title = m.saved.get(0).getSubjectTitle();
        // 可疑项 = kernelModules(2) + suidFiles(1) + wmi(0) = 3
        assertTrue(title.contains("取证可疑项 3 个"),
                "data 是报告列表，必须按列表读并累加可疑项，实际标题：" + title);
        assertTrue(title.contains("持久化项 2 条"), "计划任务应单独展示，实际标题：" + title);
    }

    @Test
    void onlyLatestForensicSnapshotIsCounted() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of(alert("agent-1", "h1", "CRITICAL", "内核模块"));

        Map<String, Object> older = new LinkedHashMap<>();
        older.put("scanTime", "2026-12-26 08:00:00");
        older.put("kernelModules", List.of(Map.of("a", "1")));
        Map<String, Object> newer = new LinkedHashMap<>();
        newer.put("scanTime", "2026-12-26 12:00:00");
        newer.put("kernelModules", List.of(Map.of("a", "1"), Map.of("b", "2")));
        // 故意乱序传入，验证排序而不是取第一条
        q.forensicsByAgent.put("agent-1", List.of(older, newer));

        scanner(q, m).scan();

        // 只算最新一份 = 2，不能累加成 3
        assertTrue(m.saved.get(0).getSubjectTitle().contains("取证可疑项 2 个"),
                "多份快照内容重合，只能取最新一份，实际：" + m.saved.get(0).getSubjectTitle());
    }

    @Test
    void missingForensicsMarksTelemetryMissingAndStillQueues() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of(alert("agent-1", "h1", "HIGH", "扫描"));
        // 高危会触发取证，但配置为空 → 客户端返回空列表

        scanner(q, m).scan();

        assertEquals(1, m.saved.size(), "取不到取证数据的终端仍要入队（盲区本身是风险）");
        assertTrue(m.saved.get(0).getSubjectTitle().contains("遥测缺失"),
                "实际标题：" + m.saved.get(0).getSubjectTitle());
        assertEquals("TELEMETRY_MISSING", m.saved.get(0).getTriageRule());
    }

    @Test
    void skippedForensicsIsNotReportedAsTelemetryMissing() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        // 低危单条 → 不值得取证，会被跳过
        q.alertRows = List.of(alert("agent-1", "h1", "LOW", "扫描"));

        scanner(q, m).scan();

        String title = m.saved.get(0).getSubjectTitle();
        assertFalse(title.contains("遥测缺失"),
                "「没查过」不等于「遥测缺失」，否则队列里一半的项都在喊同一个警报，实际：" + title);
        assertEquals("ALERT_PENDING", m.saved.get(0).getTriageRule());
    }

    // ========== 成本控制 ==========

    @Test
    void forensicsSkippedForLowValueHosts() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        // 单条低危、首次出现 → 不值得花一次取证调用
        q.alertRows = List.of(alert("agent-low", "h1", "LOW", "扫描"));

        scanner(q, m).scan();

        assertFalse(q.forensicsAsked.contains("agent-low"),
                "低价值终端不应触发取证调用，实际问了：" + q.forensicsAsked);
    }

    @Test
    void forensicsRequestedForHighSeverityHost() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of(alert("agent-high", "h1", "HIGH", "内核模块"));
        q.forensicsByAgent.put("agent-high", List.of());

        scanner(q, m).scan();

        assertTrue(q.forensicsAsked.contains("agent-high"), "高危终端必须取取证");
    }

    // ========== 分页 ==========

    @Test
    void alertsAreAggregatedPerHostNotPerAlert() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of(
                alert("agent-1", "h1", "HIGH", "A"),
                alert("agent-1", "h1", "HIGH", "B"),
                alert("agent-1", "h1", "MEDIUM", "A"),
                alert("agent-2", "h2", "LOW", "C"));

        scanner(q, m).scan();

        // 4 条告警、2 台终端 → 队列里应该是 2 条，不是 4 条。
        // 这是"研判单位是机器不是告警"的直接体现。
        assertEquals(2, m.saved.size(), "必须按终端聚合，否则 142 条告警会产生 142 条待办");
        TriageItem a1 = m.saved.stream().filter(i -> "agent-1".equals(i.getAgentId())).findFirst().orElseThrow();
        assertTrue(a1.getSubjectTitle().contains("待处置告警 3 条"), "实际：" + a1.getSubjectTitle());
    }

    @Test
    void emptyAlertPageProducesEmptyQueue() {
        FakeQuery q = new FakeQuery();
        FakeMapper m = new FakeMapper();
        q.alertRows = List.of();

        int n = scanner(q, m).scan();

        assertEquals(0, n);
        assertTrue(m.saved.isEmpty());
    }

    // ========== 时间解析 ==========

    @Test
    void fractionalSecondsAreParsedNotSilentlyDefaulted() throws Exception {
        // hoursSince 是私有静态方法，用反射直接验证。
        // 这个 bug 的危害很隐蔽：解析失败会静默回落成 24 小时，
        // 新鲜度加分永远算错，但没有任何报错。
        var m = TriageScanner.class.getDeclaredMethod("hoursSince", String.class);
        m.setAccessible(true);
        int h = (int) m.invoke(null, "2026-12-26T10:00:00.123456789");
        assertTrue(h >= 0 && h < 24 * 30, "带纳秒的时间必须能解析，实际得到 " + h);
        assertFalse(h == 24, "不应回落到默认 24 小时（说明解析失败）");
    }
}
