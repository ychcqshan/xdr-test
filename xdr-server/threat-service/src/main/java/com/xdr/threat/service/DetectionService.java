package com.xdr.threat.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xdr.common.datascope.AssetOwnershipGuard;
import com.xdr.common.datascope.DataScope;
import com.xdr.common.dto.PageResponse;
import com.xdr.common.exception.BusinessException;
import com.xdr.threat.dto.DetectionQuery;
import com.xdr.threat.mapper.DetectionMapper;
import com.xdr.threat.model.Detection;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检测发现服务：接收探针的 DETECT 事件、提供列表与研判。
 *
 * <h3>这个服务解决的核心矛盾</h3>
 * 用户要「先检测不告警」：既想让新能力（进程链检测）上线收集数据，
 * 又不希望它在告警列表和通知里制造噪声——因为还没人验证过误报率。
 *
 * <p>因此这里刻意与 {@link AlertService} 完全分开：
 * <ul>
 *   <li><b>不落 alert 表</b>。落进去之后，所有既有查询（列表、统计、看板、导出、
 *       通知）都必须"记得排除它"，漏一处就变成"没告警却有 99+ 条待处置"；</li>
 *   <li><b>不触发任何通知</b>。通知一旦发出，用户就被打扰了，再撤回也收不回注意力；</li>
 *   <li><b>可以升级</b>。研判确认（status=CONFIRMED）后由人决定是否转成告警规则，
 *       而不是系统替他决定。</li>
 * </ul>
 *
 * <h3>为什么单位条件要反查资产库</h3>
 * 与告警同一个问题：detection 表的 unit_level1..4 只在**入库那一刻**由 applyOwner
 * 写入，存量记录、以及"先报检测后登记单位"的终端这几列是空。
 * 若只按自有列筛，页面上会呈现「筛出 N 条，每行单位都是未登记」——
 * 用户会直接判定筛选是假的。所以按单位筛选时反查资产库取 agentId 集合，
 * 与自有列取并集（见 buildQuery 的注释）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class DetectionService {

    private final DetectionMapper detectionMapper;
    private final ObjectMapper objectMapper;
    private final RestTemplate restTemplate;
    private final AssetOwnershipGuard ownershipGuard;

    @Value("${xdr.services.asset-url:http://localhost:8002}")
    private String assetServiceUrl;

    /** 单页上限，与告警列表同口径。放任 size=100000 等于开一条拉全表的旁路 */
    private static final int MAX_PAGE_SIZE = 200;

    /** 单位反查的终端数上限，超过就只按自有列筛，避免拼出超长 IN 列表 */
    private static final int UNIT_AGENTS_MAX = 5000;

    private final Map<String, List<String>> unitAgentsCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> unitAgentsCacheAt = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long UNIT_AGENTS_TTL_MS = 60_000L;

    // ---------------------------------------------------------------- 接收

    /**
     * 接收一条 DETECT 事件并落 detection 表。
     *
     * <p>由 {@code AlertService.receiveEvent} 在 eventType=="DETECT" 时调用。
     * 注意：**不要**在这里顺手生成 Alert——那是 generateRuntimeAlert 的职责，
     * 而本服务存在的全部意义就是"先不生成告警"。
     *
     * @param agentId  终端标识（网关 X-Agent-Id 已注入到事件体）
     * @param rawEvent 探针上报的完整事件体，落库留档
     * @param data     内层 eventData
     */
    @SuppressWarnings("unchecked")
    public Detection ingest(String agentId, Object rawEvent, Map<String, Object> data) {
        Detection d = new Detection();
        d.setAgentId(agentId);
        d.setDetectType(text(data.get("type"), "PROCESS_CHAIN"));
        d.setRuleId(text(data.get("rule_id"), "UNKNOWN"));
        d.setRuleName(text(data.get("rule_name"), "未命名检测规则"));
        // 等级沿用告警口径。非法值收敛成 MEDIUM 而不是丢弃：
        // 丢一条检测等于丢一次可能真实的攻击线索，而降级展示只是排序靠后。
        d.setSeverity(normalizeSeverity(text(data.get("severity"), "MEDIUM")));
        d.setMitre(text(data.get("mitre"), null));
        d.setSummary(text(data.get("summary"), null));
        d.setParentText(truncate(text(data.get("parent"), null), 500));
        d.setProcessText(truncate(text(data.get("process"), null), 500));
        d.setChildCmd(truncate(text(data.get("cmd"), null), 1000));
        d.setExecUser(text(data.get("user"), null));
        d.setStatus("NEW");

        Integer pid = asInt(data.get("pid"));
        d.setChildPid(pid);

        Object extra = data.get("extra");
        if (extra instanceof Map<?, ?> em) {
            d.setParentPid(asInt(em.get("parentPid")));
            if (d.getChildPid() == null) {
                d.setChildPid(asInt(em.get("childPid")));
            }
        }

        if (data.get("chain") != null) {
            try {
                d.setChain(objectMapper.writeValueAsString(data.get("chain")));
            } catch (Exception e) {
                log.debug("序列化进程链失败: {}", e.toString());
            }
        }
        try {
            d.setRawEvent(objectMapper.writeValueAsString(rawEvent));
        } catch (Exception e) {
            log.debug("序列化原始事件失败: {}", e.toString());
        }

        applyOwner(d);
        detectionMapper.insert(d);
        log.info("检测发现入库: agent={} rule={} severity={} 父={} 子={}",
                agentId, d.getRuleId(), d.getSeverity(),
                d.getParentText(), d.getProcessText());
        return d;
    }

    /**
     * 按 (终端, 规则, 父子 pid) 判定是否已存在同一条检测。
     *
     * <p>探针侧已有 6 小时去重，这里兜的是探针重装、容器重建导致 pid 复用、
     * 以及断网补发重复上报这几种情况。返回 true 表示应跳过。
     *
     * <p>为什么不直接靠唯一索引冲突：MyBatis-Plus 的 insert 抛
     * DuplicateKeyException 会让整个事件上报接口 500，探针会认为"服务端坏了"
     * 并开始重试——一条重复数据把正常上报打成故障，代价远大于多一次 SELECT。
     */
    public boolean isDuplicate(String agentId, String ruleId, Integer parentPid, Integer childPid) {
        if (parentPid == null || childPid == null) {
            return false;
        }
        Long n = detectionMapper.selectCount(new QueryWrapper<Detection>()
                .eq("agent_id", agentId)
                .eq("rule_id", ruleId)
                .eq("parent_pid", parentPid)
                .eq("child_pid", childPid));
        return n != null && n > 0;
    }

    /**
     * 按采集窗口去重：同一终端、同一规则、同一 windowStart 只留一条。
     *
     * <p>为什么需要单独一条规则：端口扫描检测没有 pid 概念（pid 恒为 0 或缺失），
     * 走上面那个方法时 parentPid/childPid 为 null 会直接返回 false，
     * 于是每个采集周期都会 insert 一行——3 分钟一次就是 480 行/天/端口，
     * 断网补发还会把同一批事件重放一遍。
     *
     * <p>用 windowStart 而不是 created_at 做键，是因为补发的 created_at 是
     * 服务端落库时间（晚于事件发生时间），同一窗口的数据补发两次会得到
     * 两个不同的 created_at，按它去重等于没去重。
     *
     * <p>windowStart 从 raw_event 里取：Detection 实体没有这个字段，
     * 而为一个规则族单独加一列不划算——扫描事件只占检测总量的一小部分。
     */
    public boolean isDuplicateInWindow(String agentId, String ruleId, String windowStart) {
        if (windowStart == null || windowStart.isBlank()) {
            // 没有窗口标识就无法去重，放行。
            // 放行的代价是多一行记录；错判为重复的代价是丢掉真实事件，后者更严重。
            return false;
        }
        Long n = detectionMapper.selectCount(new QueryWrapper<Detection>()
                .eq("agent_id", agentId)
                .eq("rule_id", ruleId)
                .apply("JSON_UNQUOTE(JSON_EXTRACT(raw_event, '$.extra.windowStart')) = {0}", windowStart));
        return n != null && n > 0;
    }

    // ---------------------------------------------------------------- 查询

    public PageResponse<Detection> list(DetectionQuery q) {
        QueryWrapper<Detection> query = buildScopedQuery(q);

        int page = Math.max(q == null || q.getPage() == null ? 1 : q.getPage(), 1);
        int size = Math.min(Math.max(q == null || q.getSize() == null ? 20 : q.getSize(), 1), MAX_PAGE_SIZE);

        Page<Detection> p = detectionMapper.selectPage(new Page<>(page, size), query);
        backfill(query, p.getRecords());
        return PageResponse.of(p.getRecords(), p.getTotal(), p.getCurrent(), p.getSize());
    }

    /**
     * 组装**最终**查询条件：业务条件 + 组织裁剪 + 排序。
     *
     * <h3>为什么必须抽成一个方法，而不是在 list() 里依次调用</h3>
     * 这是本类唯一一处"漏一行就静默越权"的地方。最初的实现是 list() 里连着两行
     * {@code buildQuery(...); applyDataScope(...);}，而离线校验脚本只单独调用了
     * {@code buildQuery} + {@code applyDataScope} —— 于是把 list() 里的
     * applyDataScope 注释掉，**校验脚本依然 25 项全绿**：它验证的是"这个方法本身写对了"，
     * 没验证"list 真的会调它"。
     *
     * <p>这正是本项目反复遇到的失效形态：断言覆盖了组件，没覆盖接线。
     * 现在校验脚本改为直接调本方法，一旦 list() 绕过它、或它内部漏掉裁剪，断言立刻变红。
     */
    QueryWrapper<Detection> buildScopedQuery(DetectionQuery q) {
        QueryWrapper<Detection> query = buildQuery(q, resolveUnitAgents(q == null ? null : q.getUnit()));
        applyDataScope(query);
        // 次级排序用 id：created_at 精度到毫秒仍可能撞（同一批次上报），
        // 无稳定次序时翻页会出现同一行重复或整行被跳过。
        query.orderByDesc("created_at").orderByDesc("id");
        return query;
    }

    public Detection get(String id) {
        Detection d = detectionMapper.selectById(id);
        if (d == null) {
            throw new BusinessException("检测发现不存在");
        }
        // 详情必须单独校验：列表已裁剪，但 id 会出现在日志、截图、工单里，
        // 只凭 id 就能读到别单位的完整命令行与进程链。
        // 越权统一报"不存在"而不是 403——403 等于承认 id 有效，可枚举。
        ownershipGuard.assertVisible(d.getAgentId(), "检测发现");
        return d;
    }

    /**
     * 研判：把状态从 NEW 改成 CONFIRMED 或 DISMISSED。
     *
     * <p>为什么必须有这一步：检测发现的价值不是"看到"，而是"看完之后留下判断"。
     * 没有结论的检测列表会长期停在 NEW，第二次打开时无法区分
     * "这条是新出现的"还是"这条上次看过了只是没处理"——那这张表就退化成日志。
     */
    public Detection review(String id, String status, String remark, String operator) {
        Detection d = get(id);
        String s = status == null ? "" : status.trim().toUpperCase();
        if (!"NEW".equals(s) && !"CONFIRMED".equals(s) && !"DISMISSED".equals(s)) {
            throw new BusinessException("研判状态只能是 NEW / CONFIRMED / DISMISSED");
        }
        d.setStatus(s);
        d.setRemark(truncate(remark, 1000));
        d.setHandledBy(operator);
        d.setHandledAt(LocalDateTime.now());
        detectionMapper.updateById(d);
        log.info("检测研判: id={} status={} by={}", id, s, operator);
        return d;
    }

    /**
     * 统计：按等级、规则、状态、终端聚合。
     *
     * <p>不做趋势图数据（按天的时序）：检测发现是低频高价值结论，
     * 一天可能只有几条，画折线只会得到一条几乎贴地的线，
     * 反而让人以为"检测没在工作"。要给趋势，用「最近 7 天累计」这种数字更诚实。
     */
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", countBy(null, null));
        out.put("new", countBy("status", "NEW"));
        out.put("confirmed", countBy("status", "CONFIRMED"));
        out.put("dismissed", countBy("status", "DISMISSED"));
        out.put("critical", countBy("severity", "CRITICAL"));
        out.put("high", countBy("severity", "HIGH"));
        out.put("medium", countBy("severity", "MEDIUM"));
        out.put("low", countBy("severity", "LOW"));
        out.put("byRule", groupCount("rule_id", "rule_name"));
        out.put("byAgent", groupCount("agent_id", "agent_id"));
        return out;
    }

    private long countBy(String column, String value) {
        QueryWrapper<Detection> w = new QueryWrapper<>();
        if (column != null && value != null) {
            w.eq(column, value);
        }
        applyDataScope(w);
        Long n = detectionMapper.selectCount(w);
        return n == null ? 0 : n;
    }

    /**
     * 按列分组计数。用 selectMaps 而不是自己写 XML：
     * 分组字段只有两个，MyBatis-Plus 的 QueryWrapper 足够表达，
     * 多一个 XML 就多一处和实体字段名脱钩的地方（改字段名时不会报错，只会静默查出空）。
     */
    private List<Map<String, Object>> groupCount(String keyCol, String labelCol) {
        QueryWrapper<Detection> w = new QueryWrapper<>();
        w.select(keyCol + " AS k", labelCol + " AS label", "COUNT(*) AS cnt");
        w.groupBy(keyCol, labelCol);
        w.orderByDesc("cnt");
        w.last("LIMIT 20");
        applyDataScope(w);
        List<Map<String, Object>> rows = detectionMapper.selectMaps(w);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", r.get("k"));
            item.put("label", r.get("label"));
            item.put("count", r.get("cnt"));
            out.add(item);
        }
        return out;
    }

    // ---------------------------------------------------------------- 条件与权限

    /**
     * 把查询条件翻译成 QueryWrapper。**不含**组织裁剪与排序。
     *
     * <p>与 AlertService.buildQuery 保持同样的约束：必须是纯函数，
     * 不能在这里发起跨服务调用——scripts 里的 SQL 断言工具会拿
     * {@code new DetectionService(null,null,null,null)} 反射调它，
     * 一旦内部发 HTTP 就 NPE，"可被离线断言"这个特性就丢了。
     *
     * @param unitAgents 单位命中的终端集合；空表示只按自有列筛
     */
    QueryWrapper<Detection> buildQuery(DetectionQuery q, List<String> unitAgents) {
        QueryWrapper<Detection> query = new QueryWrapper<>();
        if (q == null) {
            return query;
        }
        if (StringUtils.hasText(q.getAgentId())) {
            query.eq("agent_id", q.getAgentId().trim());
        }
        if (StringUtils.hasText(q.getRuleId())) {
            query.eq("rule_id", q.getRuleId().trim());
        }
        if (StringUtils.hasText(q.getSeverity())) {
            query.eq("severity", q.getSeverity().trim().toUpperCase());
        }
        if (StringUtils.hasText(q.getStatus())) {
            query.eq("status", q.getStatus().trim().toUpperCase());
        }
        if (StringUtils.hasText(q.getDetectType())) {
            query.eq("detect_type", q.getDetectType().trim());
        }

        // 单位：自有列命中 OR 终端属于该单位。
        // 必须包一层 and(...)：不包的话 or 会把前面的 severity/status 一并旁路，
        // 变成"满足单位 OR 满足等级"，结果里混进不符合其他条件的行——
        // 用户看到的是"筛选没生效"，而实际是条件被短路了。
        if (StringUtils.hasText(q.getUnit())) {
            String unit = q.getUnit().trim();
            query.and(w -> {
                w.like("unit_level1", unit).or().like("unit_level2", unit)
                        .or().like("unit_level3", unit).or().like("unit_level4", unit);
                if (unitAgents != null && !unitAgents.isEmpty()) {
                    w.or().in("agent_id", unitAgents);
                }
            });
        }

        // 关键词跨"规则名 / 结论 / 父进程 / 子进程 / 命令行"取并集，同样包 and(...)。
        if (StringUtils.hasText(q.getKeyword())) {
            String kw = q.getKeyword().trim();
            query.and(w -> w.like("rule_name", kw)
                    .or().like("summary", kw)
                    .or().like("parent_text", kw)
                    .or().like("process_text", kw)
                    .or().like("child_cmd", kw)
                    .or().like("agent_id", kw));
        }

        LocalDateTime start = parseTime(q.getStartTime());
        if (start != null) {
            query.ge("created_at", start);
        }
        LocalDateTime end = parseTime(q.getEndTime());
        if (end != null) {
            query.le("created_at", end);
        }
        return query;
    }

    /**
     * 组织裁剪：与 AlertService.applyDataScope 同口径。
     *
     * <p>为什么这里不用 AssetOwnershipGuard 逐条判断：列表要分页，
     * 逐条判断只能在"把全表拉回内存"之后做——那等于先越权读取再丢弃，
     * 且分页总数会算错。落到 WHERE 上才是正确的做法。这也是 detection 表
     * 必须自带 unit_level1..4 的原因。
     */
    private void applyDataScope(QueryWrapper<Detection> query) {
        DataScope scope = DataScope.current();
        if (scope.isUnrestricted()) {
            return;
        }
        if (scope.getLevel() >= 1) {
            query.eq("unit_level1", scope.getUnit1());
        }
        if (scope.getLevel() >= 2) {
            query.eq("unit_level2", scope.getUnit2());
        }
        if (scope.getLevel() >= 3) {
            // 三/四级容忍未登记：终端上线时可能还没登记使用人，此时是 NULL/空串/'-'。
            // 严格等值会让本人看不到自己名下机器的数据——不是更安全，而是不可用。
            query.and(w -> w.eq("unit_level3", scope.getUnit3())
                    .or().isNull("unit_level3")
                    .or().eq("unit_level3", "")
                    .or().eq("unit_level3", "-"));
        }
        if (scope.getLevel() >= 4) {
            query.and(w -> w.eq("unit_level4", scope.getUnit4())
                    .or().isNull("unit_level4")
                    .or().eq("unit_level4", "")
                    .or().eq("unit_level4", "-"));
        }
    }

    /** 按单位关键词反查终端 agentId（带 60 秒缓存，失败降级为空表而非"全部"） */
    @SuppressWarnings("unchecked")
    private List<String> resolveUnitAgents(String unit) {
        if (!StringUtils.hasText(unit)) {
            return List.of();
        }
        String key = unit.trim();
        long now = System.currentTimeMillis();
        Long at = unitAgentsCacheAt.get(key);
        List<String> cached = unitAgentsCache.get(key);
        if (cached != null && at != null && now - at < UNIT_AGENTS_TTL_MS) {
            return cached;
        }
        List<String> ids = List.of();
        try {
            // 必须传 URI 对象而非 String：getForObject(String,...) 会把已编码的
            // %E4%BA%BA 再编一次成 %25E4...，服务端解出来是字面量，永远命中不了。
            // 该缺陷不报错，只表现为"有条件、筛出 0 条"。
            URI uri = URI.create(assetServiceUrl + "/api/v1/assets/internal/agents/by-unit?unit="
                    + URLEncoder.encode(key, StandardCharsets.UTF_8));
            Map<String, Object> resp = restTemplate.getForObject(uri, Map.class);
            if (resp != null && Integer.valueOf(200).equals(asInt(resp.get("code")))
                    && resp.get("data") instanceof List<?> list) {
                List<String> out = new ArrayList<>(list.size());
                for (Object o : list) {
                    if (o != null) {
                        out.add(String.valueOf(o));
                    }
                }
                ids = out;
            }
        } catch (Exception e) {
            // 降级方向必须"退化成只按自有列筛"，绝不能"筛出全部"
            log.warn("检测发现按单位反查终端失败 unit={}: {}", key, e.toString());
            return List.of();
        }
        if (ids.size() > UNIT_AGENTS_MAX) {
            log.warn("单位 {} 命中终端 {} 台，超过上限 {}，本次退化为仅按自有列筛",
                    key, ids.size(), UNIT_AGENTS_MAX);
            ids = List.of();
        }
        unitAgentsCache.put(key, ids);
        unitAgentsCacheAt.put(key, now);
        if (unitAgentsCache.size() > 2000) {
            unitAgentsCache.clear();
            unitAgentsCacheAt.clear();
        }
        return ids;
    }

    /** 入库时把资产归属冗余进四列，供上面 applyDataScope 直接使用 */
    @SuppressWarnings("unchecked")
    private void applyOwner(Detection d) {
        try {
            URI uri = URI.create(assetServiceUrl + "/api/v1/assets/internal/owner/" + d.getAgentId());
            Map<String, Object> resp = restTemplate.getForObject(uri, Map.class);
            if (resp != null && Integer.valueOf(200).equals(asInt(resp.get("code")))
                    && resp.get("data") instanceof Map<?, ?> body) {
                Map<String, Object> m = (Map<String, Object>) body;
                d.setIpAddress(text(m.get("ipAddress"), null));
                d.setUnitLevel1(text(m.get("unitLevel1"), null));
                d.setUnitLevel2(text(m.get("unitLevel2"), null));
                d.setUnitLevel3(text(m.get("unitLevel3"), null));
                d.setUnitLevel4(text(m.get("unitLevel4"), null));
                d.setResponsiblePerson(text(m.get("responsiblePerson"), null));
            }
        } catch (Exception e) {
            // 归属查不到不影响落库：检测结论本身有价值，单位列留空由列表回填补齐
            log.debug("检测发现回填归属失败 agent={}: {}", d.getAgentId(), e.toString());
        }
    }

    /**
     * 列表回填：把单位列为空的记录，用资产库当前归属补齐（只补内存，不落库）。
     *
     * <p>与 AlertService.backfillOwners 同源同理由：按单位能筛出 233 条，
     * 但列表里每行单位都写"未登记"，用户会判定筛选是假的。
     * 只补空字段——已有值反映"检测发生那一刻它属于哪个单位"，
     * 用今天的归属覆盖历史快照会让追溯失真。
     *
     * <p>单条补齐而不是批量接口：检测发现是低频表，一页 20 条里通常只有个别为空，
     * 批量为这几条额外写一个内部接口不值得。
     */
    @SuppressWarnings("unchecked")
    private void backfill(QueryWrapper<Detection> unused, List<Detection> rows) {
        if (rows == null || rows.isEmpty()) {
            return;
        }
        for (Detection d : rows) {
            if (StringUtils.hasText(d.getUnitLevel1()) || !StringUtils.hasText(d.getAgentId())) {
                continue;
            }
            AssetOwnershipGuard.Owner o = ownershipGuard.ownerOf(d.getAgentId());
            if (o == null) {
                continue;
            }
            d.setUnitLevel1(o.unit1());
            d.setUnitLevel2(o.unit2());
            d.setUnitLevel3(o.unit3());
            d.setUnitLevel4(o.unit4());
            if (!StringUtils.hasText(d.getResponsiblePerson())) {
                d.setResponsiblePerson(o.responsiblePerson());
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private static String normalizeSeverity(String s) {
        String v = s == null ? "" : s.trim().toUpperCase();
        return switch (v) {
            case "CRITICAL", "HIGH", "MEDIUM", "LOW" -> v;
            default -> "MEDIUM";
        };
    }

    private static LocalDateTime parseTime(String s) {
        if (!StringUtils.hasText(s)) {
            return null;
        }
        String v = s.trim().replace('T', ' ');
        if (v.length() == 10) {
            v = v + " 00:00:00";
        }
        try {
            return LocalDateTime.parse(v, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
        } catch (Exception e) {
            return null;
        }
    }

    private static String text(Object v, String fallback) {
        if (v == null) {
            return fallback;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? fallback : s;
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() > max ? s.substring(0, max) + "..." : s;
    }

    private static Integer asInt(Object v) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
