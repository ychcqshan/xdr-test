package com.xdr.threat.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.xdr.common.datascope.DataScope;
import com.xdr.common.dto.PageResponse;
import com.xdr.common.exception.BusinessException;
import com.xdr.threat.dto.AlertQuery;
import com.xdr.threat.mapper.AlertMapper;
import com.xdr.threat.mapper.EventMapper;
import com.xdr.threat.model.Alert;
import com.xdr.threat.model.Event;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

@Slf4j
@Service
@RequiredArgsConstructor
public class AlertService {

    private final AlertMapper alertMapper;
    private final EventMapper eventMapper;
    private final ObjectMapper objectMapper;
    private final org.springframework.web.client.RestTemplate restTemplate;

    @org.springframework.beans.factory.annotation.Value("${xdr.services.policy-url:http://localhost:8005}")
    private String policyServiceUrl;

    @org.springframework.beans.factory.annotation.Value("${xdr.services.asset-url:http://localhost:8002}")
    private String assetServiceUrl;

    /**
     * 资产归属缓存：agentId -> 组织快照。
     *
     * 告警是高频写入的（实时检测每分钟都可能落一条），如果每次都同步调 asset-service，
     * 会把两个服务的线程互相拖住——所以缓存 5 分钟。组织的变动频率远低于告警，
     * 这个滞后窗口可以接受；探针首次上报后就基本稳定。
     * 用 ConcurrentHashMap 而非 Caffeine，是刻意的：这里只需要防打爆下游，
     * 不需要精细淘汰策略，少一个依赖更稳。
     */
    private final Map<String, AssetOwner> ownerCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> ownerCacheAt = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long OWNER_CACHE_TTL_MS = 5 * 60 * 1000L;

    /**
     * 查询成功但资产侧尚无归属（终端刚上线、使用人还没登记）时的缓存时长。
     *
     * 不能与正常结果一样缓 5 分钟：归属是后补的，运维登记完希望下一条告警立刻带上单位，
     * 而不是等 5 分钟。但也不能完全不缓存——高频告警会对 asset-service 形成放大调用。
     * 30 秒是两者之间的折中。
     */
    private static final long OWNER_EMPTY_TTL_MS = 30 * 1000L;

    /** 归属缓存条目上限，超过即整体清空。按十万级终端规模取上限，正常远到不了 */
    private static final int OWNER_CACHE_MAX = 50000;

    /** 资产的归属信息快照，用于回填告警 */
    private record AssetOwner(String ipAddress, String unitLevel1, String unitLevel2,
            String unitLevel3, String unitLevel4, String responsiblePerson) {
        static final AssetOwner EMPTY = new AssetOwner(null, null, null, null, null, null);

        boolean isEmpty() {
            return ipAddress == null && unitLevel1 == null && unitLevel2 == null
                    && unitLevel3 == null && unitLevel4 == null && responsiblePerson == null;
        }
    }

    /**
     * 按 agentId 取资产归属。失败一律返回 EMPTY，绝不因为查不到归属就丢告警——
     * 告警的价值高于归属信息的完整度。
     */
    @SuppressWarnings("unchecked")
    private AssetOwner resolveOwner(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return AssetOwner.EMPTY;
        }
        long now = System.currentTimeMillis();
        Long at = ownerCacheAt.get(agentId);
        AssetOwner cached = ownerCache.get(agentId);
        if (cached != null && at != null) {
            // 空归属用更短的 TTL，让后补的组织信息能较快生效
            long ttl = cached.isEmpty() ? OWNER_EMPTY_TTL_MS : OWNER_CACHE_TTL_MS;
            if (now - at < ttl) {
                return cached;
            }
        }

        AssetOwner owner = AssetOwner.EMPTY;
        try {
            String url = assetServiceUrl + "/api/v1/assets/internal/owner/" + agentId;
            Map<String, Object> resp = restTemplate.getForObject(url, Map.class);
            if (resp != null && Integer.valueOf(200).equals(asInt(resp.get("code")))) {
                Object body = resp.get("data");
                if (body instanceof Map) {
                    Map<String, Object> d = (Map<String, Object>) body;
                    owner = new AssetOwner(
                            text(d.get("ipAddress"), null),
                            text(d.get("unitLevel1"), null),
                            text(d.get("unitLevel2"), null),
                            text(d.get("unitLevel3"), null),
                            text(d.get("unitLevel4"), null),
                            text(d.get("responsiblePerson"), null));
                }
            }
        } catch (Exception e) {
            // 资产服务不可用时不写缓存，下次告警继续尝试
            log.warn("查询资产归属失败 agentId={}: {}", agentId, e.toString());
            return AssetOwner.EMPTY;
        }

        ownerCache.put(agentId, owner);
        ownerCacheAt.put(agentId, now);
        // 缓存只增不减：终端数量虽有限，但 agentId 可能因重装而变更，
        // 长期运行会积累无效条目。超过阈值时整体清空，代价只是下一轮冷查询。
        if (ownerCache.size() > OWNER_CACHE_MAX) {
            ownerCache.clear();
            ownerCacheAt.clear();
        }
        return owner;
    }

    private Integer asInt(Object v) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        return null;
    }

    /** 把资产归属写进告警；查不到就留空，不用占位符污染数据 */
    private void applyOwner(Alert alert, String agentId) {
        AssetOwner owner = resolveOwner(agentId);
        if (owner.isEmpty()) {
            return;
        }
        alert.setIpAddress(owner.ipAddress());
        alert.setUnitLevel1(owner.unitLevel1());
        alert.setUnitLevel2(owner.unitLevel2());
        alert.setUnitLevel3(owner.unitLevel3());
        alert.setUnitLevel4(owner.unitLevel4());
        alert.setResponsiblePerson(owner.responsiblePerson());
    }

    /**
     * S-THR-001: 接收Agent上报事件并存储
     */
    @SuppressWarnings("unchecked")
    public Event receiveEvent(Map<String, Object> eventData) {
        Event event = new Event();
        event.setAgentId((String) eventData.get("agentId"));
        event.setEventType((String) eventData.get("eventType"));
        event.setPriority((String) eventData.getOrDefault("priority", "LOW"));
        event.setProcessed(0);
        try {
            event.setEventData(objectMapper.writeValueAsString(eventData));
        } catch (Exception e) {
            log.error("事件数据序列化失败", e);
        }
        eventMapper.insert(event);

        // 同步资产快照 (增量逻辑)
        Object rawNestedData = eventData.get("eventData");
        Map<String, Object> nestedData = null;
        if (rawNestedData instanceof Map) {
            nestedData = (Map<String, Object>) rawNestedData;
        } else if (rawNestedData instanceof String) {
            try {
                nestedData = objectMapper.readValue((String) rawNestedData, Map.class);
            } catch (Exception e) {
                log.error("解析嵌套eventData失败: {}", rawNestedData);
            }
        }

        if (nestedData != null) {
            syncAssetSnapshotRaw(event.getAgentId(), event.getEventType(), nestedData);
        }

        // S-THR-002/003: 简单规则匹配 - 基线偏差事件直接生成告警
        // 注意：基线比对结果位于嵌套 eventData 中，取外层会永远读不到 totalDiff
        if ("BASELINE_DIFF".equals(event.getEventType())) {
            generateBaselineAlert(event, nestedData);
        } else if ("INTRUSION_REPORT".equals(event.getEventType())) {
            generateIntrusionAlert(event, nestedData);
        } else if ("ALERT".equals(event.getEventType())) {
            // Agent 实时检测（命令命中、诱饵文件、PowerShell 脚本块、特征匹配）统一走这里
            generateRuntimeAlert(event, nestedData);
        }

        return event;
    }

    /**
     * S-THR-004: 告警状态管理
     */
    public Alert updateAlertStatus(String alertId, String status, String operator, String comment) {
        Alert alert = alertMapper.selectById(alertId);
        if (alert == null)
            throw new BusinessException("告警不存在");
        assertVisible(alert);

        alert.setStatus(status);
        if ("RESOLVED".equals(status) || "IGNORED".equals(status)) {
            alert.setResolvedAt(LocalDateTime.now());
            alert.setResolvedBy(operator);
            alert.setResolveComment(comment);
        }
        alertMapper.updateById(alert);
        return alert;
    }

    /** 单页上限。放任客户端传 size=100000 等于给了一条"一次拉全表"的旁路 */
    private static final int MAX_PAGE_SIZE = 200;

    /**
     * S-THR-012: 告警列表(分页+筛选)
     *
     * 组织过滤是**叠加**的，不是覆盖的：用户手选的单位条件与登录人可见范围取交集。
     * 这样即使前端传了超出权限的 unitLevel1，也不会查到自己看不到的数据。
     *
     * <h3>条件顺序</h3>
     * 用户条件先落，{@code applyDataScope} 最后落。顺序本身不影响 SQL 语义
     * （顶层条件一律 AND 连接），但保持"先业务条件、后安全裁剪"的书写顺序，
     * 是为了让阅读者一眼确认裁剪**一定被执行**——放在中间容易被后续新增的条件
     * 挤到看不见的位置。
     */
    public PageResponse<Alert> listAlerts(AlertQuery q) {
        QueryWrapper<Alert> query = buildQuery(q);

        applyDataScope(query);

        // 次级排序用 id：created_at 精度到秒，同一秒内落库的多条告警若无稳定次序，
        // 翻页会出现同一行重复出现或整行被跳过（MySQL 不保证等值行的返回顺序）。
        query.orderByDesc("created_at").orderByDesc("id");

        int page = Math.max(q.getPage(), 1);
        int size = Math.min(Math.max(q.getSize(), 1), MAX_PAGE_SIZE);

        Page<Alert> p = alertMapper.selectPage(new Page<>(page, size), query);
        return PageResponse.of(p.getRecords(), p.getTotal(), p.getCurrent(), p.getSize());
    }

    /**
     * 把查询条件翻译成 QueryWrapper。**不含**组织裁剪与排序。
     *
     * 单独抽出来的理由：条件拼装是全流程唯一"写错也不报错、只表现为结果不对"的环节，
     * 必须能被脱离数据库直接断言。scripts/AlertQuerySqlCheck.java 用真实 MyBatis-Plus
     * 调用本方法、打印生成的 SQL 片段来验证括号分组——这条路径无法用等价实现替代，
     * 因为分组行为是框架语义，不是 SQL 语义。
     */
    QueryWrapper<Alert> buildQuery(AlertQuery q) {
        QueryWrapper<Alert> query = new QueryWrapper<>();

        // ---- 精确匹配维度 ----
        if (StringUtils.hasText(q.getLevel()))
            query.eq("level", q.getLevel());
        if (StringUtils.hasText(q.getStatus()))
            query.eq("status", q.getStatus());
        if (StringUtils.hasText(q.getAgentId()))
            query.eq("agent_id", q.getAgentId());
        if (StringUtils.hasText(q.getThreatType()))
            query.eq("threat_type", q.getThreatType());
        if (StringUtils.hasText(q.getUnitLevel1()))
            query.eq("unit_level1", q.getUnitLevel1());
        if (StringUtils.hasText(q.getUnitLevel2()))
            query.eq("unit_level2", q.getUnitLevel2());
        if (StringUtils.hasText(q.getUnitLevel3()))
            query.eq("unit_level3", q.getUnitLevel3());
        if (StringUtils.hasText(q.getUnitLevel4()))
            query.eq("unit_level4", q.getUnitLevel4());
        if (StringUtils.hasText(q.getResponsiblePerson()))
            query.eq("responsible_person", q.getResponsiblePerson());

        // ---- 模糊匹配维度 ----
        //
        // 注意：LIKE 的 % 来自 MyBatis-Plus 拼接，值本身是 #{} 绑定的，
        // 所以用户在关键词里输入 % 只会被当成普通通配符（语义上多匹配几条），
        // 不构成注入。这里不做转义是刻意的：转义后 "PowerShell*" 这类
        // 带通配意图的输入会失效，而排查场景下用户反而希望通配。
        //
        // IP 用 LIKE 而非 eq：运维常只记得网段（192.168.1.），
        // 强行要求完整 IP 会让这个筛选框形同虚设。
        if (StringUtils.hasText(q.getIpAddress()))
            query.like("ip_address", q.getIpAddress().trim());

        // 关键词跨"标题 / 描述 / 终端标识 / IP"取并集。
        // 必须包一层 and(...)，否则 or 会把前面的 level、status 等条件一并旁路，
        // 变成"满足关键词 OR 满足等级"——这是列表筛选最经典的越权式误查：
        // 结果里混进了不符合其他条件的行，看起来像"筛选没生效"。
        if (StringUtils.hasText(q.getKeyword())) {
            String kw = q.getKeyword().trim();
            query.and(w -> w.like("title", kw)
                    .or().like("description", kw)
                    .or().like("agent_id", kw)
                    .or().like("ip_address", kw));
        }

        // 单位模糊：前端只有一个输入框，无法预知用户想按第几级筛，四级各试一次取并集。
        // 同样必须包 and(...)，理由同上。
        if (StringUtils.hasText(q.getUnit())) {
            String unit = q.getUnit().trim();
            query.and(w -> w.like("unit_level1", unit)
                    .or().like("unit_level2", unit)
                    .or().like("unit_level3", unit)
                    .or().like("unit_level4", unit));
        }

        // ---- 时间范围 ----
        //
        // 起止倒挂时静默交换，不报 400：el-date-picker 的 datetimerange 本身保证
        // 起<=止，出现倒挂只可能是调用方手工拼 URL，报错对运维没有帮助。
        LocalDateTime start = q.getStartTime();
        LocalDateTime end = q.getEndTime();
        if (start != null && end != null && start.isAfter(end)) {
            LocalDateTime t = start;
            start = end;
            end = t;
        }
        if (start != null)
            query.ge("created_at", start);
        if (end != null)
            query.le("created_at", end);

        return query;
    }

    /**
     * 按登录人组织层级裁剪可见告警。
     *
     * 一级单位看全部；二级限本单位及下级；三级再限到部门。
     * 规则集中在 DataScope 里，告警/资产/看板共用同一份判定，避免各处漂移。
     *
     * <h3>为什么不用 apply(sqlCondition(), sqlArgs())</h3>
     * MyBatis-Plus 的 {@code apply(String, Object...)} **不认 JDBC 的 {@code ?} 占位符**：
     * 它按 {@code {0}}、{@code {1}} 做文本替换，传入非空参数却在 SQL 里找不到 {@code {0}} 时
     * 直接抛 {@code MybatisPlusException: Please check the syntax correctness! sql not contains: "{0}"}。
     * 表现为非管理员访问告警统计/列表时 500，而管理员（不受限、不传参数）一切正常——
     * 这个不对称让问题在开发自测时很难暴露出来。
     * <p>
     * 改为逐级 {@code eq}：与 {@code AssetService.applyDataScope} 同一写法，
     * 完全不依赖占位符语义，也就不存在"换个 MP 版本就变"的风险。
     */
    private void applyDataScope(QueryWrapper<Alert> query) {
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
            // 三/四级容忍未登记：终端上线时可能还没登记使用人，此时为 NULL/空串/占位符 '-'。
            // 严格等值会让三级用户看不到自己名下已采集数据的机器——不是更安全，而是不可用。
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

    /** 告警详情 */
    public Alert getAlert(String id) {
        Alert alert = alertMapper.selectById(id);
        if (alert == null)
            throw new BusinessException("告警不存在");
        // 详情必须单独校验：列表已裁剪，但告警 id 会出现在日志、通知、共享截图中，
        // 只凭 id 就能读到别单位的完整证据链（命令行、外联 IP、文件哈希）。
        assertVisible(alert);
        return alert;
    }

    /**
     * 单条告警的组织归属校验，越权时统一按"不存在"处理。
     *
     * 返回"不存在"而不是 403 是为了不暴露 id 是否有效 —— 403 等于告诉调用者
     * 该 id 存在、只是无权访问，可用于枚举探测。
     */
    private void assertVisible(Alert alert) {
        DataScope scope = DataScope.current();
        // 三/四级容错（NULL / 空串 / '-'）由 DataScope.allows 统一处理，
        // 与列表 SQL 的裁剪口径同源——否则会出现"列表里有、点进去说告警不存在"。
        if (!scope.allows(alert.getUnitLevel1(), alert.getUnitLevel2(),
                alert.getUnitLevel3(), alert.getUnitLevel4())) {
            throw new BusinessException("告警不存在");
        }
    }

    /**
     * 告警统计(仪表盘用)
     *
     * 必须与列表同源裁剪：否则二级单位看到的列表是本单位，
     * 顶上的"待处理威胁"数字却是全集团，一眼就看出数据不一致，也是越权泄露。
     */
    public Map<String, Object> getStats() {
        DataScope scope = DataScope.current();
        // 三条统计改为按 level 逐级 <if> 拼接（见 AlertMapper 注释）：
        // 条件分支由 int level 决定，值全部走 #{uN} 绑定，不再有 ${} 文本替换。
        int level = scope.isUnrestricted() ? 0 : scope.getLevel();
        String u1 = scope.getUnit1();
        String u2 = scope.getLevel() >= 2 ? scope.getUnit2() : null;
        String u3 = scope.getLevel() >= 3 ? scope.getUnit3() : null;
        String u4 = scope.getLevel() >= 4 ? scope.getUnit4() : null;

        long total = alertMapper.selectCount(scopeWrapper(scope));
        long newCount = alertMapper.selectCount(scopeWrapper(scope).eq("status", "NEW"));

        List<Map<String, Object>> byLevel = alertMapper.countByLevelScoped(level, u1, u2, u3, u4);
        List<Map<String, Object>> trend = alertMapper.countByDayScoped(7, level, u1, u2, u3, u4);

        Map<String, Object> stats = new HashMap<>();
        stats.put("total", total);
        stats.put("new", newCount);
        stats.put("byLevel", byLevel);
        stats.put("trend7d", trend);
        return stats;
    }

    /**
     * 按组织机构聚合的威胁排名，供安全概览的监管视角使用。
     *
     * 这是替代"全球威胁情报态势"的核心数据：原来那张图没有任何真实数据源，
     * 纯粹是装饰；监管视角要回答的是"哪些单位风险最高、谁还没处置"，
     * 完全可以从告警表按 unit_level1 聚合出来。
     */
    public List<Map<String, Object>> rankByUnit() {
        DataScope scope = DataScope.current();
        return alertMapper.rankByUnit(
                scope.isUnrestricted() ? 0 : scope.getLevel(),
                scope.getUnit1(),
                scope.getLevel() >= 2 ? scope.getUnit2() : null,
                scope.getLevel() >= 3 ? scope.getUnit3() : null,
                scope.getLevel() >= 4 ? scope.getUnit4() : null);
    }

    /**
     * 构造带组织范围的空条件。
     *
     * 用 sqlCondition()（? 版本）配合 apply(cond, args)：MyBatis-Plus 会把 args 按顺序
     * 绑定到 ? 上，这是框架支持的用法。注意 Mapper 注解里已改为 level + #{uN} 的写法，
     * 与这里的 ? 占位符是两条独立路径，不要互相套用。
     */
    /**
     * 统计用的裁剪条件。与 {@link #applyDataScope(QueryWrapper)} 同一口径，
     * 只是这里每次新建 wrapper（统计各条查询互不影响）。
     *
     * <h3>为什么不复用 sqlCondition() + apply(cond, args)</h3>
     * 同 {@link #applyDataScope}：MyBatis-Plus 的 {@code apply(sql, args)} 按 {@code {0}} 替换，
     * 不认 {@code ?}，非管理员访问统计接口会直接 500。
     */
    private QueryWrapper<Alert> scopeWrapper(DataScope scope) {
        QueryWrapper<Alert> q = new QueryWrapper<>();
        if (scope.isUnrestricted()) {
            return q;
        }
        if (scope.getLevel() >= 1) {
            q.eq("unit_level1", scope.getUnit1());
        }
        if (scope.getLevel() >= 2) {
            q.eq("unit_level2", scope.getUnit2());
        }
        if (scope.getLevel() >= 3) {
            q.and(w -> w.eq("unit_level3", scope.getUnit3())
                    .or().isNull("unit_level3")
                    .or().eq("unit_level3", "")
                    .or().eq("unit_level3", "-"));
        }
        if (scope.getLevel() >= 4) {
            q.and(w -> w.eq("unit_level4", scope.getUnit4())
                    .or().isNull("unit_level4")
                    .or().eq("unit_level4", "")
                    .or().eq("unit_level4", "-"));
        }
        return q;
    }

    /**
     * 同步未解析数据的资产快照到 asset-service (让 asset-service 自行处理内部结构)
     */
    private void syncAssetSnapshotRaw(String agentId, String type, Map<String, Object> nestedData) {
        if (!"PROCESS".equals(type) && !"NETWORK".equals(type) &&
                !"SOFTWARE".equals(type) && !"USB".equals(type) && !"LOGIN".equals(type) &&
                !"TRAFFIC".equals(type) && !"INTRUSION_REPORT".equals(type) && !"DNS".equals(type))
            return;

        try {
            Map<String, Object> request = new HashMap<>();
            request.put("agentId", agentId);
            request.put("assetType", type);
            request.put("data", nestedData);

            restTemplate.postForObject(assetServiceUrl + "/api/v1/assets/internal/sync_raw", request, Object.class);
        } catch (Exception e) {
            log.error("Failed to sync raw asset snapshot to asset-service", e);
        }
    }

    /** 基线偏差生成告警 */
    private void generateBaselineAlert(Event event, Map<String, Object> data) {
        if (data == null)
            return;

        int totalDiff = ((Number) data.getOrDefault("totalDiff", 0)).intValue();
        if (totalDiff == 0)
            return;

        Alert alert = new Alert();
        alert.setAgentId(event.getAgentId());
        alert.setLevel(totalDiff > 10 ? "HIGH" : "MEDIUM");
        alert.setStatus("NEW");
        alert.setThreatType("BASELINE_VIOLATION");
        alert.setTitle("基线偏差告警: " + data.getOrDefault("type", "UNKNOWN"));
        alert.setDescription("检测到" + totalDiff + "项基线偏差");
        alert.setRawEvent(event.getEventData());
        alert.setPriority(totalDiff > 10 ? 80 : 50);
        applyOwner(alert, event.getAgentId());
        alertMapper.insert(alert);
    }

    @SuppressWarnings("unchecked")
    private void generateIntrusionAlert(Event event, Map<String, Object> data) {
        if (data == null) return;
        Map<String, Object> summary = (Map<String, Object>) data.get("summary");
        if (summary == null) return;

        int foundAnomalies = ((Number) summary.getOrDefault("foundAnomalies", 0)).intValue();
        if (foundAnomalies == 0) return;

        Alert alert = new Alert();
        alert.setAgentId(event.getAgentId());
        alert.setLevel(foundAnomalies > 5 ? "CRITICAL" : "HIGH");
        alert.setStatus("NEW");
        alert.setThreatType("INTRUSION_TRACE");
        alert.setTitle("终端入侵痕迹预警: 发现" + foundAnomalies + "项异常");
        alert.setDescription("深度取证扫描发现可疑持久化、进程伪装或反弹Shell行为，请立即排查报告详情。");
        alert.setRawEvent(event.getEventData());
        alert.setPriority(foundAnomalies > 5 ? 100 : 85);
        applyOwner(alert, event.getAgentId());
        alertMapper.insert(alert);
    }

    /**
     * Agent 实时检测告警落库。
     * 事件结构见 xdr-agent 的 report_alert：
     * {type, severity, rule_name, cmd/message, process, user, mitre, timestamp}
     */
    private void generateRuntimeAlert(Event event, Map<String, Object> data) {
        if (data == null) {
            return;
        }

        String alertType = text(data.get("type"), "UNKNOWN");
        String severity = text(data.get("severity"), "MEDIUM").toUpperCase();
        String level = normalizeLevel(severity);
        String threatType = mapThreatType(alertType);

        String title = buildAlertTitle(alertType, text(data.get("rule_name"), null));

        // 同 Agent 同标题 5 分钟内只落一条，避免脚本循环或高频事件把告警表刷爆
        LocalDateTime since = LocalDateTime.now().minusMinutes(5);
        Long duplicated = alertMapper.selectCount(new QueryWrapper<Alert>()
                .eq("agent_id", event.getAgentId())
                .eq("title", title)
                .ge("created_at", since));
        if (duplicated != null && duplicated > 0) {
            log.debug("跳过高频重复告警: agent={} title={}", event.getAgentId(), title);
            return;
        }

        Alert alert = new Alert();
        alert.setAgentId(event.getAgentId());
        alert.setLevel(level);
        alert.setStatus("NEW");
        alert.setThreatType(threatType);
        alert.setTitle(title);
        alert.setDescription(buildAlertDescription(alertType, data));
        alert.setRawEvent(event.getEventData());
        alert.setPriority(priorityOf(level));
        applyOwner(alert, event.getAgentId());
        alertMapper.insert(alert);
    }

    private String normalizeLevel(String severity) {
        return switch (severity) {
            case "CRITICAL", "HIGH", "MEDIUM", "LOW" -> severity;
            default -> "MEDIUM";
        };
    }

    private String mapThreatType(String alertType) {
        return switch (alertType) {
            case "COMMAND_EXEC" -> "SUSPICIOUS_COMMAND";
            case "RANSOMWARE_ALERT" -> "RANSOMWARE";
            case "POWERSHELL_SCRIPT_BLOCK" -> "FILELESS";
            case "SIGNATURE_MATCH" -> "SIGNATURE_MATCH";
            default -> alertType;
        };
    }

    private String buildAlertTitle(String alertType, String ruleName) {
        String prefix = switch (alertType) {
            case "COMMAND_EXEC" -> "可疑命令执行";
            case "RANSOMWARE_ALERT" -> "诱饵文件被动";
            case "POWERSHELL_SCRIPT_BLOCK" -> "可疑 PowerShell 脚本块";
            case "SIGNATURE_MATCH" -> "命中攻击特征";
            default -> "终端检测告警";
        };
        return ruleName == null || ruleName.isBlank() ? prefix : prefix + ": " + ruleName;
    }

    private String buildAlertDescription(String alertType, Map<String, Object> data) {
        StringBuilder sb = new StringBuilder();
        appendPart(sb, "命令行", text(data.get("cmd"), null));
        appendPart(sb, null, text(data.get("message"), null));
        appendPart(sb, "进程", text(data.get("process"), null));
        appendPart(sb, "父进程", text(data.get("parent"), null));
        appendPart(sb, "用户", text(data.get("user"), null));
        appendPart(sb, "MITRE", text(data.get("mitre"), null));
        if (sb.length() == 0) {
            return "检测类型: " + alertType;
        }
        String text = sb.toString();
        return text.length() > 1000 ? text.substring(0, 1000) + "..." : text;
    }

    private void appendPart(StringBuilder sb, String label, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (sb.length() > 0) {
            sb.append(" | ");
        }
        if (label != null) {
            sb.append(label).append(": ");
        }
        sb.append(value.length() > 400 ? value.substring(0, 400) + "..." : value);
    }

    private int priorityOf(String level) {
        return switch (level) {
            case "CRITICAL" -> 100;
            case "HIGH" -> 85;
            case "MEDIUM" -> 50;
            default -> 20;
        };
    }

    private String text(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String s = String.valueOf(value).trim();
        return s.isEmpty() ? fallback : s;
    }

    /** 执行响应动作 (Phase 2 & 3) */
    public void executeResponse(String alertId, String operator) {
        Alert alert = alertMapper.selectById(alertId);
        if (alert == null)
            throw new BusinessException("告警不存在");
        // 处置动作会在终端上杀进程/删文件，越权执行是"跨单位破坏"，比越权读取严重得多
        assertVisible(alert);
        if (!StringUtils.hasText(alert.getResponseAction()))
            throw new BusinessException("该告警无建议响应动作");

        log.info("执行响应动作: {} 对 告警 {}", alert.getResponseAction(), alertId);

        // Phase 3: 下发指令到 policy-service
        try {
            Map<String, Object> command = new HashMap<>();
            command.put("agentId", alert.getAgentId());
            command.put("commandType", alert.getResponseAction());
            // 如果是终端进程，提取相关联的 PID (假设存储在 rawEvent 中)
            Map<String, Object> commandData = new HashMap<>();
            if ("TERMINATE_PROCESS".equals(alert.getResponseAction())) {
                // 简单示例：从描述或rawEvent中提取PID，实际应有更结构化的存储
                commandData.put("pid", extractPidFromAlert(alert));
            }
            command.put("commandData", objectMapper.writeValueAsString(commandData));

            restTemplate.postForEntity(policyServiceUrl + "/api/v1/policies/commands", command, Void.class);

            alert.setResponseStatus("SENT");
        } catch (Exception e) {
            log.error("下发指令失败", e);
            alert.setResponseStatus("FAILED");
            alert.setResolveComment("指令下发失败: " + e.getMessage());
        }

        alertMapper.updateById(alert);
    }

    @SuppressWarnings("unchecked")
    private String extractPidFromAlert(Alert alert) {
        // 模型简化处理：从 rawEvent JSON 中提取逻辑
        try {
            Map<String, Object> event = objectMapper.readValue(alert.getRawEvent(), Map.class);
            if (event.containsKey("pid"))
                return String.valueOf(event.get("pid"));
            // 嵌套逻辑
            Map<String, Object> data = (Map<String, Object>) event.get("eventData");
            if (data != null && data.containsKey("pid"))
                return String.valueOf(data.get("pid"));
        } catch (Exception e) {
        }
        return "0";
    }
}
