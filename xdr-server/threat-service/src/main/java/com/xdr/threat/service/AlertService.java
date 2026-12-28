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
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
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
    /**
     * 检测发现服务。注意不能构成循环依赖：DetectionService 不依赖 AlertService，
     * 它只依赖 Mapper / ObjectMapper / RestTemplate / AssetOwnershipGuard。
     * 若将来 DetectionService 反过来需要 AlertService（例如"确认威胁后一键转告警"），
     * 必须改成由 DetectionService 发内部事件、AlertService 消费，
     * 不能直接互相注入——Spring 构造器注入的循环依赖会直接启动失败。
     */
    private final DetectionService detectionService;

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

    /**
     * 「单位关键词 → 该单位下的终端 agentId 集合」缓存。
     *
     * 按关键词缓存而不是全量拉一次资产表：单位关键词的组合是有限的（运维就那几个单位名），
     * 而全量拉取在十万级终端上会变成每次筛选都传几十万条 agentId，反而更糟。
     * TTL 取得比归属缓存短 —— 这个集合直接决定筛选结果，登记错单位时运维会立刻发现
     * "筛不出东西"，5 分钟的滞后在这种场景下太难受。
     */
    private final Map<String, java.util.List<String>> unitAgentsCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> unitAgentsCacheAt = new java.util.concurrent.ConcurrentHashMap<>();
    // IP 筛选的反查缓存，与单位同构（同 TTL、同规模上限、同清空策略）
    private final Map<String, java.util.List<String>> ipAgentsCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Long> ipAgentsCacheAt = new java.util.concurrent.ConcurrentHashMap<>();
    private static final long UNIT_AGENTS_TTL_MS = 60 * 1000L;

    /** 单次筛选取回的单位终端数上限。超过则只按 alert 表自有列筛，避免拼出超长 IN 列表 */
    private static final int UNIT_AGENTS_MAX = 5000;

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
     * 若本次查询带了单位条件，则去资产库反查命中的终端集合；否则返回空表。
     *
     * 单独包一层是为了让三个调用点（列表 / 归并 / 导出）写法一致，
     * 也避免在没有单位条件时白跑一次跨服务调用。
     */
    private java.util.List<String> resolveUnitAgents(AlertQuery q) {
        if (q == null || !StringUtils.hasText(q.getUnit())) {
            return java.util.Collections.emptyList();
        }
        java.util.List<String> ids = resolveAgentsByUnit(q.getUnit().trim());
        // 复用 ownerCache 的规模上限思路：集合过大时拼出的 IN 列表会让 SQL 变得不可控
        return ids.size() > UNIT_AGENTS_MAX ? java.util.Collections.emptyList() : ids;
    }

    /**
     * 按 IP 片段取该 IP 上的终端 agentId 集合（带 60 秒缓存）。
     *
     * <p>与 {@link #resolveAgentsByUnit} 同构、同用途、同降级方向：
     * 查不到就返回空列表，调用方退化成"只按 alert 表自有列筛"。
     * 绝不能因为资产服务挂了就"筛出全部"——那是更危险的降级方向。
     */
    @SuppressWarnings("unchecked")
    private java.util.List<String> resolveAgentsByIp(String ip) {
        long now = System.currentTimeMillis();
        Long at = ipAgentsCacheAt.get(ip);
        java.util.List<String> cached = ipAgentsCache.get(ip);
        if (cached != null && at != null && now - at < UNIT_AGENTS_TTL_MS) {
            return cached;
        }

        java.util.List<String> ids = java.util.Collections.emptyList();
        try {
            // 必须传 URI 对象而非 String：getForObject(String,...) 会把已编码的
            // %E4%BA%BA 再编一次成 %25E4...，服务端解出来是字面量，永远命中不了。
            // 这个缺陷不报错不抛异常，只表现为"有条件、筛出 0 条"。
            java.net.URI uri = java.net.URI.create(assetServiceUrl
                    + "/api/v1/assets/internal/agents/by-ip?ip="
                    + java.net.URLEncoder.encode(ip, java.nio.charset.StandardCharsets.UTF_8));
            Map<String, Object> resp = restTemplate.getForObject(uri, Map.class);
            if (resp != null && Integer.valueOf(200).equals(asInt(resp.get("code")))
                    && resp.get("data") instanceof java.util.List<?> list) {
                java.util.List<String> out = new java.util.ArrayList<>(list.size());
                for (Object o : list) {
                    if (o != null) {
                        out.add(String.valueOf(o));
                    }
                }
                ids = out;
            }
        } catch (Exception e) {
            log.warn("按 IP 查询终端失败 ip={}: {}", ip, e.toString());
            return java.util.Collections.emptyList();
        }

        if (ids.size() > UNIT_AGENTS_MAX) {
            log.warn("IP {} 命中终端 {} 台，超过 {} 上限，本次退化为仅按告警自有列筛选",
                    ip, ids.size(), UNIT_AGENTS_MAX);
            ids = java.util.Collections.emptyList();
        }

        ipAgentsCache.put(ip, ids);
        ipAgentsCacheAt.put(ip, now);
        if (ipAgentsCache.size() > 2000) {
            ipAgentsCache.clear();
            ipAgentsCacheAt.clear();
        }
        return ids;
    }

    /**
     * 按单位关键词取该单位下的终端 agentId 集合（带 60 秒缓存）。
     *
     * 查不到就返回空列表：调用方据此退化成"只按 alert 表自有列筛"，
     * 不会因为资产服务挂了就把单位筛选变成"筛出全部"（那是更危险的降级方向）。
     */
    @SuppressWarnings("unchecked")
    private java.util.List<String> resolveAgentsByUnit(String unit) {
        long now = System.currentTimeMillis();
        Long at = unitAgentsCacheAt.get(unit);
        java.util.List<String> cached = unitAgentsCache.get(unit);
        if (cached != null && at != null && now - at < UNIT_AGENTS_TTL_MS) {
            return cached;
        }

        java.util.List<String> ids = java.util.Collections.emptyList();
        try {
            // 必须传 URI 对象，不能传 String。
            // getForObject(String, ...) 走 UriTemplateHandler，会把 URL 里**已经编码**的
            // %E4%BA%BA 当成普通字符再编一次 → %25E4%25BA%25BA，服务端解出来是字面量
            // "%E4%BA%BA..."，模糊匹配永远命中不了。
            // 这个缺陷不报错、不抛异常，只表现为「有条件、筛出 0 条」，
            // 和「这个单位确实没有告警」在界面上完全一样。
            java.net.URI uri = java.net.URI.create(assetServiceUrl
                    + "/api/v1/assets/internal/agents/by-unit?unit="
                    + java.net.URLEncoder.encode(unit, java.nio.charset.StandardCharsets.UTF_8));
            Map<String, Object> resp = restTemplate.getForObject(uri, Map.class);
            if (resp != null && Integer.valueOf(200).equals(asInt(resp.get("code")))
                    && resp.get("data") instanceof java.util.List<?> list) {
                java.util.List<String> out = new java.util.ArrayList<>(list.size());
                for (Object o : list) {
                    if (o != null) {
                        out.add(String.valueOf(o));
                    }
                }
                ids = out;
            }
        } catch (Exception e) {
            // 资产服务不可用时不写缓存，下次筛选继续尝试
            log.warn("按单位查询终端失败 unit={}: {}", unit, e.toString());
            return java.util.Collections.emptyList();
        }

        if (ids.size() > UNIT_AGENTS_MAX) {
            log.warn("单位 {} 命中终端 {} 台，超过 {} 上限，本次退化为仅按告警自有列筛选",
                    unit, ids.size(), UNIT_AGENTS_MAX);
            ids = java.util.Collections.emptyList();
        }

        unitAgentsCache.put(unit, ids);
        unitAgentsCacheAt.put(unit, now);
        if (unitAgentsCache.size() > 2000) {
            unitAgentsCache.clear();
            unitAgentsCacheAt.clear();
        }
        return ids;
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
        } else if ("DETECT".equals(event.getEventType())) {
            // 「只检测不告警」通道：进程链检测等新能力先只收集数据，
            // 不落 alert 表、不发通知。用户要的是"先看误报率，再决定要不要告警"，
            // 所以在确认误报率可接受之前，这条分支**不得**调用任何 generate*Alert。
            //
            // 注意 event 表已经插过一条（上面 eventMapper.insert），
            // 这里再落 detection 表：event 表留原始流水，detection 表留可研判结论。
            // 两者不合并的原因见 Detection 类的注释。
            if (nestedData != null) {
                ingestDetection(event, nestedData);
            }
        }

        return event;
    }

    /**
     * 把 DETECT 事件落进 detection 表；同一 (终端, 规则, 父子 pid) 重复上报直接跳过。
     *
     * <p>去重放服务端而不是只靠探针：探针重装、容器重建会让 pid 复用，
     * 断网补发会把同一批事件重放一遍，两种情况下探针侧的 6 小时窗口都失效。
     * 这里再判一次，代价是一条 SELECT，收益是列表不会出现"同一件事 5 条记录"。
     */
    private void ingestDetection(Event event, Map<String, Object> data) {
        String ruleId = text(data.get("rule_id"), null);
        Integer parentPid = null;
        Integer childPid = asInt(data.get("pid"));
        String windowStart = null;
        if (data.get("extra") instanceof Map<?, ?> extra) {
            parentPid = asInt(extra.get("parentPid"));
            if (childPid == null) {
                childPid = asInt(extra.get("childPid"));
            }
            // 扫描类检测没有 pid，靠窗口标识区分不同批次（见 isDuplicateInWindow）
            windowStart = text(extra.get("windowStart"), null);
        }
        if (ruleId != null && detectionService.isDuplicate(event.getAgentId(), ruleId, parentPid, childPid)) {
            log.debug("跳重复检测发现: agent={} rule={} parent={} child={}",
                    event.getAgentId(), ruleId, parentPid, childPid);
            return;
        }
        // 第二条去重：按采集窗口。只对带 windowStart 的规则（端口扫描）生效，
        // 进程链检测的 windowStart 恒为 null，不会走到这里，
        // 所以它的去重行为与改动前完全一致。
        if (ruleId != null && detectionService.isDuplicateInWindow(event.getAgentId(), ruleId, windowStart)) {
            log.debug("跳同窗口检测发现: agent={} rule={} window={}",
                    event.getAgentId(), ruleId, windowStart);
            return;
        }
        detectionService.ingest(event.getAgentId(), event.getEventData(), data);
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
        QueryWrapper<Alert> query = buildQuery(q, resolveUnitAgents(q));

        applyDataScope(query);

        // 次级排序用 id：created_at 精度到秒，同一秒内落库的多条告警若无稳定次序，
        // 翻页会出现同一行重复出现或整行被跳过（MySQL 不保证等值行的返回顺序）。
        query.orderByDesc("created_at").orderByDesc("id");

        int page = Math.max(q.getPage(), 1);
        int size = Math.min(Math.max(q.getSize(), 1), MAX_PAGE_SIZE);

        Page<Alert> p = alertMapper.selectPage(new Page<>(page, size), query);
        backfillOwners(p.getRecords());
        return PageResponse.of(p.getRecords(), p.getTotal(), p.getCurrent(), p.getSize());
    }

    /**
     * 把一页告警里为空的归属字段，用资产库的当前归属补齐（只补内存对象，不落库）。
     *
     * <h3>为什么必须补</h3>
     * 单位筛选走的是「资产库反查」：按单位能筛出 233 条。但列表里的单位列读的是
     * alert 表自己的 {@code unit_level1..4}，这些列只在告警**入库那一刻**由
     * {@code applyOwner} 写入——存量告警、以及"先出告警后登记单位"的终端，这四列一直是空。
     * 结果就是用户在界面上看到「筛出 233 条，每行所属单位都写着未登记」，
     * 会直接判定筛选是假的。**筛选口径与展示口径不一致，比筛不出来更糟**：
     * 前者让人以为数据错了，后者只让人以为没数据。
     *
     * <h3>为什么只在内存补、不回写库</h3>
     * 回写要处理"单位变更后同步"，还得为每一页写 20 次 UPDATE，把只读查询变成写路径。
     * 查询时补齐的口径永远等于资产库当前状态，不需要任何一致性维护。
     *
     * <h3>为什么只补空字段</h3>
     * 告警入库时写入的归属是"事件发生那一刻"的快照。已有值说明当时就登记了，
     * 保留它才能反映"告警发生时它在哪个单位"；用今天的归属覆盖历史快照，
     * 会让一条三个月前的告警突然改到新单位名下，追溯就失真了。
     */
    private void backfillOwners(java.util.List<Alert> alerts) {
        if (alerts == null || alerts.isEmpty()) {
            return;
        }
        // 只把真正缺归属的终端送去反查：大多数页面上没几条为空，没必要整页都查
        java.util.LinkedHashSet<String> need = new java.util.LinkedHashSet<>();
        for (Alert a : alerts) {
            if (a == null || !StringUtils.hasText(a.getAgentId())) {
                continue;
            }
            boolean missingUnit = !StringUtils.hasText(a.getUnitLevel1())
                    && !StringUtils.hasText(a.getUnitLevel2())
                    && !StringUtils.hasText(a.getUnitLevel3())
                    && !StringUtils.hasText(a.getUnitLevel4());
            boolean missingPerson = !StringUtils.hasText(a.getResponsiblePerson());
            boolean missingIp = !StringUtils.hasText(a.getIpAddress());
            if (missingUnit || missingPerson || missingIp) {
                need.add(a.getAgentId());
            }
        }
        if (need.isEmpty()) {
            return;
        }

        java.util.Map<String, java.util.Map<String, Object>> owners = resolveOwners(need);
        if (owners.isEmpty()) {
            return;
        }
        for (Alert a : alerts) {
            if (a == null) {
                continue;
            }
            java.util.Map<String, Object> o = owners.get(a.getAgentId());
            if (o == null) {
                continue;
            }
            if (!StringUtils.hasText(a.getIpAddress())) {
                a.setIpAddress(text(o.get("ipAddress"), null));
            }
            if (!StringUtils.hasText(a.getUnitLevel1())) {
                a.setUnitLevel1(text(o.get("unitLevel1"), null));
            }
            if (!StringUtils.hasText(a.getUnitLevel2())) {
                a.setUnitLevel2(text(o.get("unitLevel2"), null));
            }
            if (!StringUtils.hasText(a.getUnitLevel3())) {
                a.setUnitLevel3(text(o.get("unitLevel3"), null));
            }
            if (!StringUtils.hasText(a.getUnitLevel4())) {
                a.setUnitLevel4(text(o.get("unitLevel4"), null));
            }
            if (!StringUtils.hasText(a.getResponsiblePerson())) {
                a.setResponsiblePerson(text(o.get("responsiblePerson"), null));
            }
        }
    }

    /**
     * 批量取归属，带缓存（与 {@link #resolveOwner} 共用同一张 ownerCache）。
     *
     * 失败一律返回空表：归属取不到就显示"未登记"，绝不能因为资产服务抖动就让列表报错——
     * 告警本身的价值高于归属信息的完整度。
     */
    @SuppressWarnings("unchecked")
    private java.util.Map<String, java.util.Map<String, Object>> resolveOwners(
            java.util.Collection<String> agentIds) {
        java.util.Map<String, java.util.Map<String, Object>> out = new java.util.HashMap<>();
        java.util.List<String> miss = new java.util.ArrayList<>();
        long now = System.currentTimeMillis();

        for (String id : agentIds) {
            AssetOwner cached = ownerCache.get(id);
            Long at = ownerCacheAt.get(id);
            if (cached != null && at != null && !cached.isEmpty()) {
                out.put(id, ownerToMap(cached));
            } else {
                miss.add(id);
            }
        }
        if (miss.isEmpty()) {
            return out;
        }

        try {
            java.net.URI uri = java.net.URI.create(assetServiceUrl
                    + "/api/v1/assets/internal/owners?agentIds="
                    + java.net.URLEncoder.encode(String.join(",", miss),
                            java.nio.charset.StandardCharsets.UTF_8));
            Map<String, Object> resp = restTemplate.getForObject(uri, Map.class);
            if (resp != null && Integer.valueOf(200).equals(asInt(resp.get("code")))
                    && resp.get("data") instanceof Map<?, ?> data) {
                for (Map.Entry<?, ?> e : data.entrySet()) {
                    String agentId = String.valueOf(e.getKey());
                    if (!(e.getValue() instanceof Map<?, ?> m)) {
                        continue;
                    }
                    java.util.Map<String, Object> one = new java.util.HashMap<>();
                    m.forEach((k, v) -> one.put(String.valueOf(k), v));
                    out.put(agentId, one);
                    // 顺手写进单条缓存，后续详情页/批量处置不必再查一次
                    AssetOwner owner = new AssetOwner(
                            text(one.get("ipAddress"), null),
                            text(one.get("unitLevel1"), null),
                            text(one.get("unitLevel2"), null),
                            text(one.get("unitLevel3"), null),
                            text(one.get("unitLevel4"), null),
                            text(one.get("responsiblePerson"), null));
                    ownerCache.put(agentId, owner);
                    ownerCacheAt.put(agentId, now);
                }
            }
        } catch (Exception e) {
            // 不写缓存：下次请求继续尝试
            log.warn("批量取资产归属失败 count={}: {}", miss.size(), e.toString());
        }
        return out;
    }

    private java.util.Map<String, Object> ownerToMap(AssetOwner o) {
        java.util.Map<String, Object> m = new java.util.HashMap<>();
        m.put("ipAddress", o.ipAddress());
        m.put("unitLevel1", o.unitLevel1());
        m.put("unitLevel2", o.unitLevel2());
        m.put("unitLevel3", o.unitLevel3());
        m.put("unitLevel4", o.unitLevel4());
        m.put("responsiblePerson", o.responsiblePerson());
        return m;
    }

    /** 导出行数上限。导出是「一次性拿全量」的语义，必须有天花板，否则等于开放全表下载 */
    private static final int MAX_EXPORT_ROWS = 50000;

    /**
     * 按「事件」维度归并告警（S-THR-015）。
     *
     * <h3>为什么要这个视图</h3>
     * 同一台终端上的同一类问题会周期性反复触发。本地实测：
     * {@code AGENT-C5A18802691D425F} 一条「基线偏差告警: PROCESS」累计 193 条，
     * 标题完全一致、时间跨两天。列表按「条」展示时它是 193 行噪声，
     * 运营根本无法从里面看出"其实只有 1 个问题、已持续 2 天"。
     * 「同一条告警反复出现」的疑问就是这么产生的。
     *
     * <h3>归并键为什么是 agent + threatType + title</h3>
     * 只用 agent + threatType 太粗：「基线偏差」下不同检测项的 title 不同，
     * 合并会把几个无关问题揉成一团，用户点进去看到的样本也无法代表整体。
     * 加上 title 之后，每组内部的记录是**同一个问题**的重复发生，语义才成立。
     *
     * <h3>为什么必须在数据库层归并</h3>
     * 前端聚合会破坏分页：接口返回 20 条原始记录，前端合并成 5 组，
     * 页码总数、每页条数全部失真，用户翻到第 3 页会看到重复的分组。
     * 所以做成独立查询接口，聚合与分页都在 SQL 里完成。
     *
     * <h3>可见性</h3>
     * 复用 buildQuery + applyDataScope，与列表同一口径。
     * 归并视图不得成为「看到列表里没有的数据」的旁路。
     */
    public PageResponse<Map<String, Object>> listAlertGroups(AlertQuery q) {
        QueryWrapper<Alert> query = buildGroupQuery(q);

        // MP 对 group by 的分页支持较别扭（COUNT 会被包成子查询），
        // 这里先取全部分组再在内存切页。分组数量是"终端数 × 问题类型数"的量级，
        // 远小于原始告警条数（实测 271 条 → 个位数分组），可接受。
        List<Map<String, Object>> all = alertMapper.selectMaps(query);

        int page = Math.max(q.getPage(), 1);
        int size = Math.min(Math.max(q.getSize(), 1), MAX_PAGE_SIZE);
        int from = Math.min((page - 1) * size, all.size());
        int to = Math.min(from + size, all.size());
        return PageResponse.of(all.subList(from, to), (long) all.size(), page, size);
    }

    /**
     * 组装归并视图的完整查询（条件 + 裁剪 + 聚合列 + 分组 + 排序）。
     *
     * 单独抽出是为了让 scripts/AlertGroupSqlCheck.java 能调用**同一份**逻辑来断言 SQL 结构。
     * 首版校验器自己另写了一份 select，结果断言的真实聚合列根本不在被测 SQL 里——
     * 4 项"失败"全是校验器的错，不是代码的错。这正是"等价实现只能证明我以为"的典型。
     */
    QueryWrapper<Alert> buildGroupQuery(AlertQuery q) {
        QueryWrapper<Alert> query = buildQuery(q, resolveUnitAgents(q));
        applyDataScope(query);

        query.select("agent_id AS agentId",
                "threat_type AS threatType",
                "title AS title",
                "MIN(id) AS sampleId",
                // 不能直接 MAX(level)：level 是字符串，字典序 CRITICAL < HIGH < LOW < MEDIUM，
                // MAX 会得出 MEDIUM，把"最高级别"算成中危。必须先映射成数值再取最大，再映回文本。
                // ELSE 分支必须写常量 ''：写成 ELSE level 会让 level 成为非聚合列，
                // 触发 only_full_group_by（ERROR 1055）—— 这是真实执行才暴露的，结构校验看不出来。
                "CASE MAX(CASE level WHEN 'CRITICAL' THEN 4 WHEN 'HIGH' THEN 3"
                        + " WHEN 'MEDIUM' THEN 2 WHEN 'LOW' THEN 1 ELSE 0 END)"
                        + " WHEN 4 THEN 'CRITICAL' WHEN 3 THEN 'HIGH'"
                        + " WHEN 2 THEN 'MEDIUM' WHEN 1 THEN 'LOW' ELSE 'UNKNOWN' END AS maxLevel",
                "COUNT(*) AS occurrences",
                "MIN(created_at) AS firstSeen",
                "MAX(created_at) AS lastSeen",
                "SUM(CASE WHEN status = 'NEW' THEN 1 ELSE 0 END) AS pendingCount",
                "COUNT(DISTINCT DATE(created_at)) AS activeDays");

        query.groupBy("agent_id", "threat_type", "title");
        // 按最近一次发生倒序：运营关心"现在还在发生的问题"，不是"历史上最多的"。
        // 用 lastSeen 别名而不是 MAX(created_at)：MP 会对 orderBy 的入参做列名处理，
        // 传聚合表达式可能被加反引号变成非法列名（本校验器已验证别名排序可行）。
        query.orderByDesc("lastSeen");
        return query;
    }


    /**
     * 某个「事件」下的全部明细告警（S-THR-015 配套）。
     *
     * <h3>为什么必须有这个接口</h3>
     * 归并视图告诉用户"这条事件出现了 193 次"，但点进去只能看到 1 条代表告警。
     * 界面上写 193、详情里 1 条，用户对不上账，自然判定归并是假的。
     * 「一个事件 → 它的全部明细」是归并视图成立的前提：没有明细，归并只是一张统计表。
     *
     * <h3>归并键必须与 buildGroupQuery 完全一致</h3>
     * 三个条件（agent_id / threat_type / title）全部用 {@code eq}，不是 {@code like}：
     * 归并是 SQL {@code GROUP BY} 的等值语义，这里用 like 会把
     * 「标题 A」和「标题 A-变体」一并返回，条数就超过了组的 occurrences。
     *
     * <h3>为什么还要带上原筛选条件</h3>
     * 用户在页面上筛了「高危 + 近 7 天」再看归并视图，那么事件详情里也必须只包含
     * 这个范围内的明细。否则详情条数会大于列表上写的次数——又是同一个"对不上账"。
     * 所以这里复用 buildQuery + applyDataScope，与列表/归并同一口径。
     * 归并键的 eq 条件加在 buildQuery 之后，两者是 AND 关系。
     */
    public PageResponse<Alert> listGroupMembers(AlertQuery q, String agentId, String threatType, String title) {
        QueryWrapper<Alert> query = buildQuery(q, resolveUnitAgents(q));
        applyDataScope(query);

        // 归并键：三者齐备才构成一个确定的"事件"。缺任何一项都拒绝，
        // 否则会把整台终端或整个类型的所有告警当成一个事件返回。
        if (!StringUtils.hasText(agentId) || !StringUtils.hasText(threatType) || !StringUtils.hasText(title)) {
            throw new BusinessException("缺少事件标识，无法定位事件明细");
        }
        query.eq("agent_id", agentId).eq("threat_type", threatType).eq("title", title);

        // 与列表同样按时间倒序：运维点进事件是想看"最近这次什么时候发生的"，
        // id 作次级排序避免同秒记录在翻页时重复或遗漏（MySQL 不保证等值行顺序）。
        query.orderByDesc("created_at").orderByDesc("id");

        int page = Math.max(q.getPage(), 1);
        int size = Math.min(Math.max(q.getSize(), 1), MAX_PAGE_SIZE);

        Page<Alert> p = alertMapper.selectPage(new Page<>(page, size), query);
        backfillOwners(p.getRecords());
        return PageResponse.of(p.getRecords(), p.getTotal(), p.getCurrent(), p.getSize());
    }

    /**
     * 导出告警为 CSV（S-THR-013）。
     *
     * <h3>为什么复用 buildQuery + applyDataScope 而不是另写一条 SQL</h3>
     * 导出是**最容易变成越权旁路**的接口：它不分页、直接吐全量，一旦条件与裁剪跟列表
     * 走了两套实现，就会出现「列表看不到、导出全都有」。这里刻意走与 {@link #listAlerts}
     * 完全相同的两个方法，保证「导出结果 ⊆ 列表可见范围」是结构性的，而不是靠人记得同步。
     *
     * <h3>为什么不用 selectPage 取数据</h3>
     * 导出要的是全量，用分页循环会重复查询 COUNT 且更容易在并发写入时漏行。
     * 这里直接 selectList + limit 兜底：条件是同一套，只是不切页。
     */
    public String exportCsv(AlertQuery q) {
        QueryWrapper<Alert> query = buildQuery(q, resolveUnitAgents(q));
        applyDataScope(query);
        query.orderByDesc("created_at").orderByDesc("id");
        // last("LIMIT n") 是 MP 支持的文本追加，n 来自本类常量、非外部入参，无注入面
        query.last("LIMIT " + MAX_EXPORT_ROWS);

        List<Alert> rows = alertMapper.selectList(query);

        // 导出同样要回填归属：否则会出现"界面上有单位、导出的表格里全是空"——
        // 导出文件是要发给上级/做审计留档的，单位列缺失比界面空白更难解释。
        // 分批（每批 200）而不是一次性把几万条 agentId 拼进一个 URL：
        // 那会撞上资产服务的 200 上限，也会拼出超长的请求行。
        for (int i = 0; i < rows.size(); i += 200) {
            backfillOwners(rows.subList(i, Math.min(i + 200, rows.size())));
        }

        StringBuilder sb = new StringBuilder();
        // BOM：否则 Excel 打开中文列会乱码（与资产导出同一处理）
        sb.append('\uFEFF');
        sb.append("发现时间,威胁级别,告警标题,告警类型,处理状态,受影响终端(AgentID),IP地址,一级单位,二级单位,三级单位,四级单位,责任人,处置状态,处置结果\n");

        DateTimeFormatter dtf = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        for (Alert a : rows) {
            sb.append(csv(a.getCreatedAt() == null ? "" : a.getCreatedAt().format(dtf))).append(',')
                    .append(csv(levelText(a.getLevel()))).append(',')
                    .append(csv(a.getTitle())).append(',')
                    .append(csv(typeText(a.getThreatType()))).append(',')
                    .append(csv(statusText(a.getStatus()))).append(',')
                    .append(csv(a.getAgentId())).append(',')
                    .append(csv(a.getIpAddress())).append(',')
                    .append(csv(a.getUnitLevel1())).append(',')
                    .append(csv(a.getUnitLevel2())).append(',')
                    .append(csv(a.getUnitLevel3())).append(',')
                    .append(csv(a.getUnitLevel4())).append(',')
                    .append(csv(a.getResponsiblePerson())).append(',')
                    .append(csv(responseStatusText(a.getResponseStatus()))).append(',')
                    .append(csv(a.getResolveComment()))
                    .append('\n');
        }
        return sb.toString();
    }

    /**
     * 批量改状态（S-THR-014）。
     *
     * <h3>为什么逐条 assertVisible 而不是一条 UPDATE ... WHERE id IN (...)</h3>
     * 批量接口的典型漏洞是「前端只勾选了自己看得到的行，后端就默认都可见」。
     * 但 id 是客户端传的，攻击者可以塞入任意 id。一条批量 UPDATE 若不加裁剪，
     * 等于给了一次跨单位批量改数据的能力。这里逐条校验可见性，
     * 越权的**静默跳过并计数**而不是整批失败——批量场景下"部分成功"比"全丢"更有用，
     * 但必须把跳过数返回给前端，否则用户会以为全改了。
     */
    public Map<String, Object> batchUpdateStatus(List<String> ids, String status, String operator,
            String comment) {
        if (ids == null || ids.isEmpty()) {
            throw new BusinessException("请先选择要处理的告警");
        }
        if (!StringUtils.hasText(status)) {
            throw new BusinessException("请指定目标状态");
        }
        // 单次批量上限：防止一次传几十万个 id 把服务拖死
        if (ids.size() > 500) {
            throw new BusinessException("单次最多处理 500 条");
        }

        int updated = 0;
        int skipped = 0;
        for (String id : ids) {
            if (!StringUtils.hasText(id)) {
                continue;
            }
            Alert alert = alertMapper.selectById(id);
            // 不存在与不可见一律计入 skipped：不区分二者，避免用批量接口探测
            // "某个 id 到底是否存在"（与详情接口报"不存在"而非 403 是同一考虑）
            if (alert == null || !DataScope.current().allows(alert.getUnitLevel1(),
                    alert.getUnitLevel2(), alert.getUnitLevel3(), alert.getUnitLevel4())) {
                skipped++;
                continue;
            }
            alert.setStatus(status);
            if ("RESOLVED".equals(status) || "IGNORED".equals(status)) {
                alert.setResolvedAt(LocalDateTime.now());
                alert.setResolvedBy(operator);
                alert.setResolveComment(comment);
            }
            alertMapper.updateById(alert);
            updated++;
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("updated", updated);
        r.put("skipped", skipped);
        return r;
    }

    /** CSV 转义：一律加引号，内部引号翻倍（与资产导出同口径，便于两个文件的解析行为一致） */
    private String csv(String v) {
        if (v == null || v.isEmpty()) {
            return "\"\"";
        }
        return "\"" + v.replace("\"", "\"\"") + "\"";
    }

    private String levelText(String level) {
        if (level == null)
            return "";
        return switch (level.toUpperCase()) {
            case "CRITICAL" -> "严重";
            case "HIGH" -> "高危";
            case "MEDIUM" -> "中危";
            case "LOW" -> "低危";
            default -> level;
        };
    }

    private String statusText(String status) {
        if (status == null)
            return "";
        return switch (status.toUpperCase()) {
            case "NEW" -> "待处理";
            case "ACKNOWLEDGED" -> "已确认";
            case "RESOLVED" -> "已解决";
            case "IGNORED" -> "已忽略";
            default -> status;
        };
    }

    private String typeText(String type) {
        if (type == null)
            return "";
        return switch (type.toUpperCase()) {
            case "FILELESS" -> "可疑 PowerShell 脚本块";
            case "INTRUSION_TRACE" -> "入侵痕迹";
            case "BASELINE_VIOLATION" -> "基线偏差";
            case "SUSPICIOUS_COMMAND" -> "可疑命令执行";
            case "SIGNATURE_MATCH" -> "命中攻击特征";
            case "RANSOMWARE" -> "勒索行为";
            case "USB_POLICY_FAILED" -> "外设管控异常";
            default -> type;
        };
    }

    private String responseStatusText(String s) {
        if (s == null)
            return "";
        return switch (s.toUpperCase()) {
            case "PENDING" -> "待执行";
            case "SENT" -> "已下发";
            case "EXECUTED" -> "已执行";
            case "FAILED" -> "执行失败";
            case "CANCELED" -> "已取消";
            default -> s;
        };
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
        return buildQuery(q, java.util.Collections.emptyList());
    }

    /**
     * 带"单位命中终端集合"的查询构造。
     *
     * <h3>为什么要拆成两个重载，而不是在 buildQuery 里直接查资产服务</h3>
     * {@code buildQuery} 必须是**纯函数**：scripts/AlertQuerySqlCheck.java 用反射
     * 直接调用它、打印生成的 SQL 片段来断言括号分组，它拿到的实例是
     * {@code new AlertService(null,null,null,null)}——一旦方法内部发起 HTTP 调用，
     * 校验器立刻 NPE，等于把"能被离线断言"这个特性弄丢了。
     * 所以跨服务取数放在调用方，把结果作为参数传进来。
     *
     * @param unitAgents 该单位下的终端 agentId；空表示"只按 alert 表自有列筛"
     */
    QueryWrapper<Alert> buildQuery(AlertQuery q, java.util.List<String> unitAgents) {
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
        // IP 模糊。
        //
        // 与下面的单位条件同源问题，必须同样处理：alert 表的 ip_address 只在告警
        // 入库那一刻由 applyOwner 写入，存量告警这一列是 NULL。而列表展示时
        // backfillOwners 会把资产库的 IP 补进内存对象 —— 于是界面上每行都有 IP、
        // 按 IP 一筛却是 0 条。只靠 like 是筛不出来的，必须把"该 IP 对应的终端"
        // 一并纳入：① 表内自有列能命中（新告警）；② agent_id 属于该 IP 的终端
        // （存量告警）。两者取并集，同样要包一层 and(...) 防止 or 旁路其他条件。
        if (StringUtils.hasText(q.getIpAddress())) {
            String ipKw = q.getIpAddress().trim();
            java.util.List<String> ipAgents = resolveAgentsByIp(ipKw);
            query.and(w -> {
                w.like("ip_address", ipKw);
                if (!ipAgents.isEmpty()) {
                    w.or().in("agent_id", ipAgents);
                }
            });
        }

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

        // 单位模糊。
        //
        // 这里有两套口径必须同时成立，缺一就会出现"有条件、筛不到"：
        //   ① alert 表的 unit_level1..4 —— 新告警入库时由 applyOwner 写入，能命中；
        //   ② 调用方传入的 agentId 集合 —— 存量告警、以及"先出告警后登记单位"的终端，
        //      alert 表这四列是空的，只靠 ① 永远筛不出它们。
        // 所以条件是「四列任一匹配 OR agent_id 属于该单位下的终端」，两者取并集。
        //
        // 也必须包一层 and(...)：否则内部的 or 会把前面 level、status 等条件一并旁路。
        if (StringUtils.hasText(q.getUnit())) {
            String unit = q.getUnit().trim();
            java.util.List<String> agents = unitAgents == null
                    ? java.util.Collections.emptyList() : unitAgents;
            query.and(w -> {
                w.like("unit_level1", unit)
                        .or().like("unit_level2", unit)
                        .or().like("unit_level3", unit)
                        .or().like("unit_level4", unit);
                if (!agents.isEmpty()) {
                    w.or().in("agent_id", agents);
                }
            });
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
     * 纯粹是装饰；监管视角要回答的是"哪些单位风险最高、谁还没处置"。
     *
     * <h3>为什么不在 SQL 里 GROUP BY unit_level1</h3>
     * {@code alert.unit_level1} 只在告警**入库那一刻**由 {@code applyOwner} 写入。
     * 存量告警、以及"先出告警后登记单位"的终端，这一列一直是 NULL。SQL 直接按它分组
     * 会把这些行整行丢掉——于是出现最糟的一种不一致：
     * **同一屏上，列表里 233 条告警每行都写着"某某单位"，排名图却说"暂无数据"。**
     * 用户不会认为"数据没填"，只会认为排名图是假的。
     *
     * <p>所以这里改为「按终端聚合 → 用资产库当前归属回填 → 再按单位合并」，
     * 回填直接复用列表/导出同一个 {@code backfillOwners}，口径不可能漂移。
     * 排序与 TOP10 截断也放到合并之后做：先在 SQL 里 LIMIT 会把
     * 同一单位拆散在多个终端分组里，截断后合并出来的数是不全的。
     */
    public List<Map<String, Object>> rankByUnit() {
        DataScope scope = DataScope.current();

        // 回填的单位信息来自资产库，与告警本身无关，这里只需构造最小的 Alert 承载 agentId。
        // 单独跑一遍而不是复用列表的 Page：排名要的是全量终端组合（当前数十行），不是某一页。
        java.util.List<Map<String, Object>> groups = alertMapper.rankByAgentUnit();
        if (groups == null || groups.isEmpty()) {
            return java.util.Collections.emptyList();
        }

        java.util.List<Alert> carriers = new java.util.ArrayList<>(groups.size());
        for (Map<String, Object> g : groups) {
            Alert a = new Alert();
            a.setAgentId(text(g.get("agentId"), null));
            a.setUnitLevel1(text(g.get("unitLevel1"), null));
            carriers.add(a);
        }
        // 只补内存对象，不落库：告警入库时的归属是"事件发生那一刻"的快照，
        // 用今天的归属回写历史会篡改追溯。查询时补齐则永远等于资产库当前状态。
        backfillOwners(carriers);

        // 合并键是一级单位；单位仍为空的归入"未登记"，
        // 而不是丢掉——"271 条告警一条单位都没登记"本身就是需要监管看到的事实。
        java.util.Map<String, long[]> agg = new java.util.LinkedHashMap<>();
        java.util.Map<String, String> nameOf = new java.util.HashMap<>();
        for (int i = 0; i < carriers.size(); i++) {
            Alert a = carriers.get(i);
            Map<String, Object> g = groups.get(i);

            // 范围裁剪放在回填之后：裁剪要拿补齐后的单位去比，
            // 在回填前裁会因为存量告警该列为空而把本属于本单位的记录误裁掉。
            if (!scope.allows(a.getUnitLevel1(), a.getUnitLevel2(),
                    a.getUnitLevel3(), a.getUnitLevel4())) {
                continue;
            }

            String unit = text(a.getUnitLevel1(), null);
            String key = unit == null ? "\u0000UNREGISTERED" : unit;
            if (unit != null) {
                nameOf.putIfAbsent(key, unit);
            }

            long[] acc = agg.computeIfAbsent(key, k -> new long[3]);
            acc[0] += nz(asInt(g.get("total")));
            acc[1] += nz(asInt(g.get("pending")));
            acc[2] += nz(asInt(g.get("severe")));
        }

        java.util.List<Map<String, Object>> out = new java.util.ArrayList<>(agg.size());
        agg.forEach((key, acc) -> {
            Map<String, Object> row = new HashMap<>();
            // 未登记的显示为一个明确的名字，前端不必再判断 null
            row.put("unitName", nameOf.getOrDefault(key, "未登记单位"));
            row.put("total", acc[0]);
            row.put("pending", acc[1]);
            row.put("severe", acc[2]);
            out.add(row);
        });

        // 排序口径与前端图的预期一致：先看高危数，再看总量
        out.sort((x, y) -> {
            int c = Long.compare(num(y.get("severe")), num(x.get("severe")));
            return c != 0 ? c : Long.compare(num(y.get("total")), num(x.get("total")));
        });
        return out.size() > 10 ? new java.util.ArrayList<>(out.subList(0, 10)) : out;
    }

    private static long nz(Integer v) {
        return v == null ? 0L : v.longValue();
    }

    private static long num(Object v) {
        return v instanceof Number n ? n.longValue() : 0L;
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
