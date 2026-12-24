package com.xdr.asset.service;

import com.fasterxml.jackson.core.type.TypeReference;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xdr.asset.dto.AssetDetailDTO;
import com.xdr.asset.mapper.AssetMapper;
import com.xdr.asset.mapper.AssetUserMapper;
import com.xdr.asset.model.Asset;
import com.xdr.asset.model.AssetUser;
import com.xdr.common.dto.PageResponse;
import com.xdr.common.exception.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
@RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class AssetService {

    private final AssetMapper assetMapper;
    private final AssetUserMapper assetUserMapper;
    private final com.xdr.asset.service.HostAssetRecordService hostAssetRecordService;
    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    private final com.xdr.asset.client.ThreatServiceClient threatServiceClient;
    private final com.xdr.asset.client.BaselineServiceClient baselineServiceClient;
    private final org.springframework.web.client.RestTemplate restTemplate;

    @org.springframework.beans.factory.annotation.Value("${xdr.services.policy-url:http://localhost:8005}")
    private String policyServiceUrl;

    /** 按 agentId 取资产主记录；供 threat-service 回填归属用 */
    public Asset findByAgentId(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return null;
        }
        return assetMapper.selectOne(
                new LambdaQueryWrapper<Asset>().eq(Asset::getAgentId, agentId).last("LIMIT 1"));
    }

    /** 按 agentId 取资产使用人登记信息（含三四级单位）；供 threat-service 回填归属用 */
    public AssetUser findUserByAgentId(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            return null;
        }
        return assetUserMapper.selectOne(
                new LambdaQueryWrapper<AssetUser>().eq(AssetUser::getAgentId, agentId).last("LIMIT 1"));
    }

    /**
     * 按 IP 片段反查终端 agentId（供 threat-service 的 IP 筛选使用）。
     *
     * <h3>为什么与 findAgentIdsByUnit 同源</h3>
     * 完全相同的坑：告警表的 ip_address 只在告警入库那一刻由 applyOwner 写入，
     * 存量告警这一列全是 NULL。而列表展示时 backfillOwners 会从资产库把 IP 补上，
     * 于是界面上每行都有 IP、按 IP 一筛却是 0 条 —— 展示口径与筛选口径不一致，
     * 用户会直接判定筛选是假的。
     *
     * <p>单位字段已经用「反查 agentId 集合 + agent_id IN (...)」修过，IP 当时漏了。
     * 这里补齐，两条条件走同一套机制，避免以后再分叉。
     *
     * <h3>为什么用 LIKE</h3>
     * 与 AlertQuery.ipAddress 的注释一致：运维常只记得网段（192.168.1.），
     * 要求输入完整 IP 会让筛选框形同虚设。
     *
     * @param ip IP 或网段片段；空白返回空列表
     * @return agentId 列表；无命中返回空列表（不返回 null）
     */
    public java.util.List<String> findAgentIdsByIp(String ip) {
        if (!StringUtils.hasText(ip)) {
            return java.util.Collections.emptyList();
        }
        String kw = ip.trim();
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                        .select(Asset::getAgentId)
                        .like(Asset::getIpAddress, kw))
                .forEach(a -> {
                    if (StringUtils.hasText(a.getAgentId())) {
                        ids.add(a.getAgentId());
                    }
                });
        return new java.util.ArrayList<>(ids);
    }

    /**
     * 按单位关键词反查终端 agentId（供 threat-service 的单位筛选使用）。
     *
     * <h3>为什么要从归属反查、而不是让调用方比对告警上的单位列</h3>
     * 告警表的 unit_level1..4 只在告警入库那一刻写入一次。存量告警、
     * 以及"先出告警、后登记单位"的终端，这四列一直是空 —— 于是按单位筛选
     * 看起来有条件、实际永远筛不到。把归属当作"资产库的实时事实"来查，
     * 单位变更后立刻生效，也不需要迁移历史告警数据。
     *
     * <h3>为什么两表都要查</h3>
     * 一二级单位可能登记在 asset 表，三四级单位与部门在 asset_user 表。
     * 调用方只有一个关键词，无法预知它落在哪一级，所以两表各模糊一次取并集。
     *
     * @return agentId 列表；无命中返回空列表（不返回 null，调用方省一次判空）
     */
    public java.util.List<String> findAgentIdsByUnit(String unit) {
        if (!StringUtils.hasText(unit)) {
            return java.util.Collections.emptyList();
        }
        String kw = unit.trim();
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();

        // asset 表只有一二级单位；department 也在这里（历史数据的部门落位）
        assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .select(Asset::getAgentId)
                .and(w -> w.like(Asset::getUnitLevel1, kw)
                        .or().like(Asset::getUnitLevel2, kw)
                        .or().like(Asset::getDepartment, kw)))
                .forEach(a -> {
                    if (StringUtils.hasText(a.getAgentId())) {
                        ids.add(a.getAgentId());
                    }
                });

        // asset_user 表存三四级单位与使用人所在部门
        assetUserMapper.selectList(new LambdaQueryWrapper<AssetUser>()
                .select(AssetUser::getAgentId)
                .and(w -> w.like(AssetUser::getUnitLevel1, kw)
                        .or().like(AssetUser::getUnitLevel2, kw)
                        .or().like(AssetUser::getUnitLevel3, kw)
                        .or().like(AssetUser::getUnitLevel4, kw)
                        .or().like(AssetUser::getDepartment, kw)))
                .forEach(u -> {
                    if (StringUtils.hasText(u.getAgentId())) {
                        ids.add(u.getAgentId());
                    }
                });

        return new java.util.ArrayList<>(ids);
    }

    /**
     * 批量取多台终端的归属信息（IP / 四级单位 / 责任人），供告警列表回填展示用。
     *
     * <h3>为什么必须批量</h3>
     * 告警一页 20 条，逐条调用 {@code /owner/{agentId}} 就是 20 次跨服务往返，
     * 一次列表查询被放大成 20 次 RPC，翻页时会明显卡。
     *
     * <h3>为什么要有这个接口（而不只是性能问题）</h3>
     * 告警筛选走「资产库反查」：按单位能筛出 233 条。但列表里显示的单位列读的是
     * alert 表自己的四列，那些列只在告警**入库那一刻**由 applyOwner 写入，
     * 存量告警全是空。于是界面上会出现「筛出 233 条，每行单位都写未登记」，
     * 用户必然判定功能坏了。这里把一页的归属一次补齐，筛选口径与展示口径合一。
     *
     * <h3>合并口径</h3>
     * 与单条 {@code /owner/{agentId}} 一致：asset 表提供 IP 与一二级单位，
     * asset_user 表提供三四级单位与使用人，后者优先（登记窗口填的就是它）。
     *
     * @param agentIds 待查终端，调用方已去重并限长
     * @return agentId → 归属字段；查不到的终端不出现在结果里（调用方按"缺失即未登记"处理）
     */
    public java.util.Map<String, java.util.Map<String, Object>> findOwnersByAgentIds(
            java.util.List<String> agentIds) {
        java.util.Map<String, java.util.Map<String, Object>> out = new java.util.LinkedHashMap<>();
        if (agentIds == null || agentIds.isEmpty()) {
            return out;
        }

        java.util.Map<String, Asset> byAgent = new java.util.HashMap<>();
        assetMapper.selectList(new LambdaQueryWrapper<Asset>()
                .select(Asset::getAgentId, Asset::getIpAddress, Asset::getHostname,
                        Asset::getUnitLevel1, Asset::getUnitLevel2,
                        Asset::getDepartment, Asset::getResponsiblePerson)
                .in(Asset::getAgentId, agentIds))
                .forEach(a -> {
                    if (StringUtils.hasText(a.getAgentId())) {
                        byAgent.put(a.getAgentId(), a);
                    }
                });

        java.util.Map<String, AssetUser> userByAgent = new java.util.HashMap<>();
        assetUserMapper.selectList(new LambdaQueryWrapper<AssetUser>()
                .select(AssetUser::getAgentId, AssetUser::getUnitLevel1, AssetUser::getUnitLevel2,
                        AssetUser::getUnitLevel3, AssetUser::getUnitLevel4,
                        AssetUser::getDepartment, AssetUser::getUsername)
                .in(AssetUser::getAgentId, agentIds))
                .forEach(u -> {
                    if (StringUtils.hasText(u.getAgentId())) {
                        userByAgent.put(u.getAgentId(), u);
                    }
                });

        for (String agentId : agentIds) {
            Asset a = byAgent.get(agentId);
            AssetUser u = userByAgent.get(agentId);
            if (a == null && u == null) {
                // 资产库里根本没有这台终端（例如已删除或从未登记）：
                // 不放进结果，调用方据此显示"未登记"，与"登记了但字段为空"区分开
                continue;
            }
            java.util.Map<String, Object> m = new java.util.HashMap<>();
            if (a != null) {
                m.put("ipAddress", a.getIpAddress());
                m.put("hostname", a.getHostname());
                m.put("unitLevel1", a.getUnitLevel1());
                m.put("unitLevel2", a.getUnitLevel2());
                m.put("department", a.getDepartment());
                m.put("responsiblePerson", a.getResponsiblePerson());
            }
            if (u != null) {
                // asset_user 更权威：登记窗口填的就是这两级，覆盖 asset 表的补拷值
                m.put("unitLevel1", firstText(u.getUnitLevel1(), (String) m.get("unitLevel1")));
                m.put("unitLevel2", firstText(u.getUnitLevel2(), (String) m.get("unitLevel2")));
                m.put("unitLevel3", u.getUnitLevel3());
                m.put("unitLevel4", u.getUnitLevel4());
                m.put("department", firstText(u.getDepartment(), (String) m.get("department")));
                m.put("responsiblePerson",
                        firstText(u.getUsername(), (String) m.get("responsiblePerson")));
            }
            out.put(agentId, m);
        }
        return out;
    }

    /** 取第一个非空白的值，避免"后表的空值覆盖前表的有效值" */
    private static String firstText(String preferred, String fallback) {
        return (preferred != null && !preferred.isBlank()) ? preferred : fallback;
    }

    /**
     * S-ASSET-001: 资产自动注册/更新 (心跳时调用)
     */
    public Asset registerOrUpdate(String agentId, Map<String, Object> assetData) {        Asset asset = assetMapper.selectOne(
                new LambdaQueryWrapper<Asset>().eq(Asset::getAgentId, agentId));

        if (asset == null) {
            asset = new Asset();
            asset.setAgentId(agentId);
        }

        asset.setHostname((String) assetData.getOrDefault("hostname", asset.getHostname()));
        asset.setOsType((String) assetData.getOrDefault("osType", asset.getOsType()));
        asset.setOsVersion((String) assetData.getOrDefault("osVersion", asset.getOsVersion()));
        asset.setCpuArch((String) assetData.getOrDefault("cpuArch", asset.getCpuArch()));
        asset.setCpuModel((String) assetData.getOrDefault("cpuModel", asset.getCpuModel()));
        asset.setAgentVersion((String) assetData.getOrDefault("agentVersion", asset.getAgentVersion()));
        asset.setIpAddress((String) assetData.getOrDefault("ipAddress", asset.getIpAddress()));
        asset.setMacAddress((String) assetData.getOrDefault("macAddress", asset.getMacAddress()));

        // 不可路由地址只记一条 WARN，不拒收：APIPA 说明终端链路通但没拿到 DHCP 租约，
        // 是有效的现场诊断信息（探针侧 2.5.2 / 3.2.1 起已修主网卡识别，这里防旧探针继续写脏值）。
        String reportedIp = asset.getIpAddress();
        if (com.xdr.common.util.IpAddresses.isApipa(reportedIp)) {
            log.warn("终端 {} 上报的 IP 为 APIPA 地址 {}，可能 DHCP 不可用；建议升级探针至 2.5.2/3.2.1 以上",
                    agentId, reportedIp);
        }

        if (assetData.containsKey("memoryTotal")) {
            asset.setMemoryTotal(((Number) assetData.get("memoryTotal")).longValue());
        }
        if (assetData.containsKey("diskTotal")) {
            asset.setDiskTotal(((Number) assetData.get("diskTotal")).longValue());
        }

        asset.setStatus("ONLINE");
        asset.setLastHeartbeat(LocalDateTime.now());

        // 动态计算安全健康分 (Phase 16 核心)
        asset.setRiskScore(calculateHealthScore(agentId));

        // 补齐权属信息：如果 AssetUser 表已有数据，则同步过来 (解决注册顺序导致的缺失问题)
        AssetUser userInfo = assetUserMapper.selectOne(new LambdaQueryWrapper<AssetUser>().eq(AssetUser::getAgentId, agentId));
        if (userInfo != null) {
            asset.setUnitLevel1(userInfo.getUnitLevel1());
            asset.setUnitLevel2(userInfo.getUnitLevel2());
            asset.setDepartment(userInfo.getDepartment());
            asset.setResponsiblePerson(userInfo.getUsername());
        }

        if (asset.getId() == null) {
            assetMapper.insert(asset);
        } else {
            assetMapper.updateById(asset);
        }
        return asset;
    }

    /**
     * S-ASSET-012: 资产动态评分模型
     * 健康分 = 100 - (告警权重分 + 基线偏离分 + 下线惩罚)
     */
    private int calculateHealthScore(String agentId) {
        int score = 100;

        // 1. 告警扣分
        try {
            List<Map<String, Object>> alerts = threatServiceClient.getActiveAlerts(agentId);
            for (Map<String, Object> alert : alerts) {
                String level = (String) alert.get("level");
                score -= switch (level) {
                    case "CRITICAL" -> 40;
                    case "HIGH" -> 20;
                    case "MEDIUM" -> 10;
                    case "LOW" -> 5;
                    default -> 0;
                };
            }
        } catch (Exception e) {
            /* fallback */ }

        // 2. 基线偏离扣分
        try {
            Map<String, Object> baselineStats = baselineServiceClient.getBaselineStatus(agentId);
            if (baselineStats != null && baselineStats.containsKey("details")) {
                @SuppressWarnings("unchecked")
                Map<String, Integer> details = (Map<String, Integer>) baselineStats.get("details");
                for (Integer count : details.values()) {
                    if (count > 0) {
                        score -= 15; // 每个存在偏离的基线类型扣15分
                    }
                }
            }
        } catch (Exception e) {
            /* fallback */ }

        return Math.max(0, score);
    }

    /**
     * S-ASSET-004: 资产搜索筛选(分页)
     */
    /**
     * 旧的位置参数版本，保留给服务内部调用（TopologyService 需要"拿一批资产"的简单入口）。
     *
     * 新增外部查询请用 {@link #listAssets(AssetQuery)}：位置参数在 9 个 String 时
     * 极容易传错一格且编译期无感。此方法不再对外暴露为 HTTP 参数。
     */
    public PageResponse<Asset> listAssets(int page, int size, String keyword,
            String osType, String status, String groupId, String unitLevel1, String unitLevel2,
            String responsiblePerson) {
        LambdaQueryWrapper<Asset> query = buildAssetQuery(keyword, osType, status, groupId,
                unitLevel1, unitLevel2, responsiblePerson);
        query.orderByDesc(Asset::getLastHeartbeat);

        Page<Asset> p = assetMapper.selectPage(new Page<>(page, size), query);
        return PageResponse.of(p.getRecords(), p.getTotal(), p.getCurrent(), p.getSize());
    }

    /**
     * 资产台账导出：与列表共用同一套筛选条件，保证"页面上看到什么，导出就是什么"。
     * ids 非空时优先按选中项导出，用于勾选后批量导出。
     *
     * <h3>为什么用 AssetQuery 而不是继续加位置参数</h3>
     * 原先这里收 7 个 String，列表走 {@code buildAssetQuery(AssetQuery)}，两条路径各拼一遍条件。
     * 结果就是本轮实际发生的偏差：列表新加了 {@code unit} / {@code ipAddress}，
     * 导出没跟上——页面上筛出 3 台，导出的 CSV 却是 36 台。
     * 导出不走分页、直接吐全量，条件少一个不会有任何报错，
     * 只会让人拿到一份"比界面能看到的多"的台账，这是最难被发现的偏差。
     * 改为收查询对象后，条件只有 {@code buildAssetQuery} 一处实现，结构上不可能再漂移。
     */
    public List<Asset> listForExport(AssetQuery q, List<String> ids, int limit) {
        if (ids != null && !ids.isEmpty()) {
            // 按 id 导出同样要过组织裁剪：ids 来自前端传入，可以被手工改写。
            // 之前这里直接 in(id, ids) 而不套 applyDataScope，等于给了一条"知道 id 就能导出
            // 任意单位资产台账"的旁路——导出的表格比页面上能看到的更多，是最难察觉的泄露。
            LambdaQueryWrapper<Asset> byId = new LambdaQueryWrapper<Asset>()
                    .in(Asset::getId, ids)
                    .orderByDesc(Asset::getLastHeartbeat);
            applyDataScope(byId);
            return assetMapper.selectList(byId);
        }
        LambdaQueryWrapper<Asset> query = buildAssetQuery(q);
        query.orderByDesc(Asset::getLastHeartbeat);
        query.last("LIMIT " + Math.max(1, Math.min(limit, 20000)));
        return assetMapper.selectList(query);
    }

    /** 筛选条件单点维护，避免列表与导出两处条件漂移 */
    private LambdaQueryWrapper<Asset> buildAssetQuery(String keyword, String osType, String status,
            String groupId, String unitLevel1, String unitLevel2, String responsiblePerson) {
        LambdaQueryWrapper<Asset> query = new LambdaQueryWrapper<>();

        if (StringUtils.hasText(keyword)) {
            query.and(q -> q
                    .like(Asset::getHostname, keyword)
                    .or().like(Asset::getIpAddress, keyword)
                    .or().like(Asset::getAgentId, keyword));
        }
        if (StringUtils.hasText(osType)) {
            query.eq(Asset::getOsType, osType);
        }
        if (StringUtils.hasText(status)) {
            query.eq(Asset::getStatus, status);
        }
        if (StringUtils.hasText(groupId)) {
            query.eq(Asset::getGroupId, groupId);
        }
        if (StringUtils.hasText(unitLevel1)) {
            query.eq(Asset::getUnitLevel1, unitLevel1);
        }
        if (StringUtils.hasText(unitLevel2)) {
            query.eq(Asset::getUnitLevel2, unitLevel2);
        }
        if (StringUtils.hasText(responsiblePerson)) {
            query.eq(Asset::getResponsiblePerson, responsiblePerson);
        }

        applyDataScope(query);
        return query;
    }

    /**
     * 资产查询对象（替代 8 个位置参数）。
     *
     * 全是 String 时"传错一格"编译期发现不了，只表现为筛选结果不对——
     * 与告警侧改成 AlertQuery 是同一个理由。
     */
    public static class AssetQuery {
        private int page = 1;
        private int size = 20;
        private String keyword;
        private String osType;
        private String status;
        private String groupId;
        private String unitLevel1;
        private String unitLevel2;
        /** 跨四级模糊匹配：运维通常只记得"华北"，不记得具体到第几级 */
        private String unit;
        /** IP 模糊：常只记得网段 */
        private String ipAddress;
        private String responsiblePerson;

        public int getPage() { return page; }
        public void setPage(int v) { this.page = v; }
        public int getSize() { return size; }
        public void setSize(int v) { this.size = v; }
        public String getKeyword() { return keyword; }
        public void setKeyword(String v) { this.keyword = v; }
        public String getOsType() { return osType; }
        public void setOsType(String v) { this.osType = v; }
        public String getStatus() { return status; }
        public void setStatus(String v) { this.status = v; }
        public String getGroupId() { return groupId; }
        public void setGroupId(String v) { this.groupId = v; }
        public String getUnitLevel1() { return unitLevel1; }
        public void setUnitLevel1(String v) { this.unitLevel1 = v; }
        public String getUnitLevel2() { return unitLevel2; }
        public void setUnitLevel2(String v) { this.unitLevel2 = v; }
        public String getUnit() { return unit; }
        public void setUnit(String v) { this.unit = v; }
        public String getIpAddress() { return ipAddress; }
        public void setIpAddress(String v) { this.ipAddress = v; }
        public String getResponsiblePerson() { return responsiblePerson; }
        public void setResponsiblePerson(String v) { this.responsiblePerson = v; }
    }

    /** 单页上限，防止一次拉全表（与告警侧同口径） */
    private static final int MAX_PAGE_SIZE = 200;

    /** 按查询对象取资产分页（S-ASSET-006） */
    public PageResponse<Asset> listAssets(AssetQuery q) {
        LambdaQueryWrapper<Asset> query = buildAssetQuery(q);
        query.orderByDesc(Asset::getLastHeartbeat);

        int page = Math.max(q.getPage(), 1);
        int size = Math.min(Math.max(q.getSize(), 1), MAX_PAGE_SIZE);
        Page<Asset> p = assetMapper.selectPage(new Page<>(page, size), query);
        return PageResponse.of(p.getRecords(), p.getTotal(), p.getCurrent(), p.getSize());
    }

    /** 按查询对象组装条件。单位/IP 走模糊，其余与旧逻辑一致。 */
    LambdaQueryWrapper<Asset> buildAssetQuery(AssetQuery q) {
        LambdaQueryWrapper<Asset> query = buildAssetQuery(q.getKeyword(), q.getOsType(),
                q.getStatus(), q.getGroupId(), q.getUnitLevel1(), q.getUnitLevel2(),
                q.getResponsiblePerson());

        if (StringUtils.hasText(q.getIpAddress())) {
            query.like(Asset::getIpAddress, q.getIpAddress().trim());
        }
        // 单位跨级模糊：asset 表只有一二级列，但运维输入"华北"时不该关心它落在第几级。
        // 用嵌套 and 包住 or —— 否则 OR 会与顶层其他条件平级，把 osType/status 全部旁路
        // （与告警侧 v2.18.2 踩的是同一个坑：SQL 的 AND 优先级高于 OR）。
        if (StringUtils.hasText(q.getUnit())) {
            String unit = q.getUnit().trim();
            query.and(w -> w.like(Asset::getUnitLevel1, unit)
                    .or().like(Asset::getUnitLevel2, unit)
                    .or().like(Asset::getDepartment, unit));
        }
        return query;
    }


    /**
     * 按登录人组织层级裁剪资产可见范围。
     *
     * 与告警侧共用 DataScope，规则单点定义：一级看全部，二级看本级及下级，三级看本级及部门。
     * 注意 asset 表只有 unit_level1/unit_level2 两列（三四级在 asset_user 表），
     * 所以三级用户在这里只能裁到二级——更细的部门维度需要关联 asset_user，
     * 当前先保证"不越界看到其他单位"，不做过度过滤（宁可多看到本二级单位内的数据）。
     */
    private void applyDataScope(LambdaQueryWrapper<Asset> query) {
        com.xdr.common.datascope.DataScope scope = com.xdr.common.datascope.DataScope.current();
        if (scope.isUnrestricted()) {
            return;
        }
        if (scope.getLevel() >= 1 && StringUtils.hasText(scope.getUnit1())) {
            query.eq(Asset::getUnitLevel1, scope.getUnit1());
        }
        if (scope.getLevel() >= 2 && StringUtils.hasText(scope.getUnit2())) {
            query.eq(Asset::getUnitLevel2, scope.getUnit2());
        }
    }

    /**
     * 按 agentId 取数前的归属校验（所有以 agentId 为入口的接口都必须先过这一关）。
     *
     * <h3>为什么列表裁剪不够</h3>
     * 列表接口做了范围裁剪，但 {@code /assets/{agentId}/summary}、{@code /events}、
     * {@code /traffic-peers}、{@code /details} 等接口的入参是 agentId——
     * agentId 是终端自己在注册时生成的标识，会以明文出现在告警详情、日志、共享截图里。
     * 只要不校验归属，把这些 id 换个前缀拼进 URL 就能读到其他单位的进程、外联、取证报告。
     * 这是"列表已裁剪"造成的假安全感：真正的越权入口在详情类接口上。
     *
     * <h3>为什么按"不存在"返回而不是"无权限"</h3>
     * 与 {@link #assertVisible} 保持一致：403 会告诉攻击者该 id 有效、只是无权访问，
     * 相当于提供了可枚举的探测面。统一报"资产不存在"，让有效与无效 id 无法区分。
     */
    private void assertAgentVisible(String agentId) {
        if (!StringUtils.hasText(agentId)) {
            throw new BusinessException("资产不存在");
        }
        com.xdr.common.datascope.DataScope scope = com.xdr.common.datascope.DataScope.current();
        if (scope.isUnrestricted()) {
            return;
        }
        Asset asset = assetMapper.selectOne(
                new LambdaQueryWrapper<Asset>().eq(Asset::getAgentId, agentId));
        if (asset == null) {
            throw new BusinessException("资产不存在");
        }
        assertVisible(asset);
    }

    /**
     * S-ASSET-002: 资产详情
     */
    public Asset getAssetDetail(String id) {
        Asset asset = assetMapper.selectById(id);
        if (asset == null)
            throw new BusinessException("资产不存在");
        // 详情页同样要挡越权：否则把列表里的 id 记下来就能直接看别单位的机器
        assertVisible(asset);
        return asset;
    }

    /** 越权访问时按"不存在"处理，避免暴露 id 是否有效 */
    private void assertVisible(Asset asset) {
        // 资产表只有 unit_level1/2 两级（三/四级只存在于 asset_user），
        // 因此后两级传 null：判定口径由 DataScope 统一维护，这里不再各自实现，
        // 避免资产、告警、基线、合规四处的容错规则逐渐漂移。
        com.xdr.common.datascope.DataScope scope = com.xdr.common.datascope.DataScope.current();
        if (!scope.allows(asset.getUnitLevel1(), asset.getUnitLevel2(), null, null)) {
            throw new BusinessException("资产不存在");
        }
    }

    /**
     * S-ASSET-006: 心跳离线检测 - 5分钟无心跳标记OFFLINE
     */
    @Scheduled(fixedRate = 60000) // 每分钟检查
    public void checkHeartbeat() {
        LocalDateTime threshold = LocalDateTime.now().minusMinutes(5);
        List<Asset> onlineAssets = assetMapper.selectList(
                new LambdaQueryWrapper<Asset>()
                        .eq(Asset::getStatus, "ONLINE")
                        .lt(Asset::getLastHeartbeat, threshold));
        for (Asset asset : onlineAssets) {
            asset.setStatus("OFFLINE");
            assetMapper.updateById(asset);
        }
    }

    /**
     * S-ASSET-008: 保存/更新终端登记信息（联动同步至资产表）。
     *
     * <h3>两种调用方，写入语义必须不同</h3>
     * 「安装时命令行填写」与「事后网页修改」都要支持，但只要两者都写同一行，
     * 就会出现互相覆盖：运维在页面上把某台服务器从「待分配」改成「某局」，
     * 探针下次重启又按 config.yaml 里的旧值写回去，页面上看起来像"改了没生效"。
     *
     * 因此按调用方分两套语义：
     * <ul>
     *   <li><b>探针（fromUser=false）</b>：只补齐空字段。已有的非空值视为"人工修正过"，
     *       探针无权覆盖。这样重装/重启都不会抹掉运维的维护结果。</li>
     *   <li><b>用户（fromUser=true）</b>：全量覆盖，允许清空。
     *       同时做数据权限校验——否则二级单位账号可以把别单位的终端改成自己名下，
     *       等于给自己扩权。</li>
     * </ul>
     *
     * <h3>为什么"清空"要写空串而不是 null</h3>
     * MyBatis-Plus 的 updateById 默认跳过 null 字段，传 null 等于"不修改"，
     * 页面上点了清空却毫无反应。要真正清空必须落空串。
     */
    public void saveAssetUser(String agentId, AssetUser info) {
        saveAssetUser(agentId, info, false, null);
    }

    public void saveAssetUser(String agentId, AssetUser info, boolean fromUser, String agentHeaderId) {
        if (!StringUtils.hasText(agentId)) {
            throw new BusinessException("资产不存在");
        }
        if (info == null) {
            throw new BusinessException("登记信息不能为空");
        }
        // 探针路径：网关已校验路径 agentId 与令牌 subject 一致，这里再兜一次，
        // 防止绕过网关直连服务端口写入他人登记信息。
        if (!fromUser && StringUtils.hasText(agentHeaderId) && !agentHeaderId.equals(agentId)) {
            throw new BusinessException("资产不存在");
        }
        // 用户路径：必须先确认这台终端在自己可见范围内
        if (fromUser) {
            assertAgentVisible(agentId);
        }

        AssetUser existing = assetUserMapper.selectOne(
                new LambdaQueryWrapper<AssetUser>().eq(AssetUser::getAgentId, agentId));

        if (existing == null) {
            info.setAgentId(agentId);
            // 空值统一落空串，避免 NOT NULL 列（username）插入失败
            normalizeBlank(info);
            assetUserMapper.insert(info);
            syncAssetOwner(agentId, info);
            return;
        }

        AssetUser merged = fromUser ? info : mergeAgentReport(existing, info);
        merged.setId(existing.getId());
        merged.setAgentId(agentId);
        normalizeBlank(merged);
        // 用显式空串覆盖，让 updateById 真正写回"清空"意图
        assetUserMapper.updateById(merged);
        syncAssetOwner(agentId, merged);
    }

    /**
     * 探针上报与人填信息合并：只补空位，不覆盖已有值。
     *
     * 逐字段判断而不是整行跳过——典型场景是页面上只填了单位和责任人，
     * 手机号还是空的，此时探针带来的手机号应当补进去。
     */
    private AssetUser mergeAgentReport(AssetUser existing, AssetUser report) {
        AssetUser out = new AssetUser();
        out.setUsername(pickFirst(existing.getUsername(), report.getUsername()));
        out.setUnitLevel1(pickFirst(existing.getUnitLevel1(), report.getUnitLevel1()));
        out.setUnitLevel2(pickFirst(existing.getUnitLevel2(), report.getUnitLevel2()));
        out.setUnitLevel3(pickFirst(existing.getUnitLevel3(), report.getUnitLevel3()));
        out.setUnitLevel4(pickFirst(existing.getUnitLevel4(), report.getUnitLevel4()));
        out.setDepartment(pickFirst(existing.getDepartment(), report.getDepartment()));
        out.setPost(pickFirst(existing.getPost(), report.getPost()));
        out.setPhone(pickFirst(existing.getPhone(), report.getPhone()));
        out.setEmail(pickFirst(existing.getEmail(), report.getEmail()));
        return out;
    }

    /** 取第一个非空（去空白后）的值；都空则返回空串而非 null，保证能被 updateById 写回 */
    private String pickFirst(String... values) {
        for (String v : values) {
            if (v != null && !v.trim().isEmpty()) {
                return v.trim();
            }
        }
        return "";
    }

    /** null 与纯空白都归一成空串：null 会被 updateById 跳过，等于清空失败 */
    private void normalizeBlank(AssetUser u) {
        if (u.getUsername() == null || u.getUsername().trim().isEmpty()) {
            // username 是 NOT NULL 列，未填时落占位值，前端按"未登记"展示
            u.setUsername("未登记");
        } else {
            u.setUsername(u.getUsername().trim());
        }
        u.setUnitLevel1(blankToEmpty(u.getUnitLevel1()));
        u.setUnitLevel2(blankToEmpty(u.getUnitLevel2()));
        u.setUnitLevel3(blankToEmpty(u.getUnitLevel3()));
        u.setUnitLevel4(blankToEmpty(u.getUnitLevel4()));
        u.setDepartment(blankToEmpty(u.getDepartment()));
        u.setPost(blankToEmpty(u.getPost()));
        u.setPhone(blankToEmpty(u.getPhone()));
        u.setEmail(blankToEmpty(u.getEmail()));
    }

    private String blankToEmpty(String v) {
        return v == null ? "" : v.trim();
    }

    /** 联动同步至 Asset 表，确保列表页数据准确（冗余存储以换取查询性能） */
    private void syncAssetOwner(String agentId, AssetUser info) {
        Asset asset = assetMapper.selectOne(new LambdaQueryWrapper<Asset>().eq(Asset::getAgentId, agentId));
        if (asset == null) {
            return;
        }
        asset.setUnitLevel1(info.getUnitLevel1());
        asset.setUnitLevel2(info.getUnitLevel2());
        asset.setDepartment(info.getDepartment());
        asset.setResponsiblePerson("未登记".equals(info.getUsername()) ? "" : info.getUsername());
        assetMapper.updateById(asset);
    }

    /** 统计数据 (仪表盘用)，必须与列表同源裁剪 */
    public Map<String, Object> getStats() {
        com.xdr.common.datascope.DataScope scope = com.xdr.common.datascope.DataScope.current();
        if (scope.isUnrestricted()) {
            long total = assetMapper.selectCount(null);
            long online = assetMapper.selectCount(
                    new LambdaQueryWrapper<Asset>().eq(Asset::getStatus, "ONLINE"));
            return Map.of("total", total, "online", online, "offline", total - online);
        }
        // 二级/三级单位只能看到本单位口径：顶上"终端总数"若仍是全网数字，
        // 与下面的列表一眼就对不上，既是越权泄露也是明显的产品缺陷。
        LambdaQueryWrapper<Asset> totalQ = new LambdaQueryWrapper<>();
        applyDataScope(totalQ);
        long total = assetMapper.selectCount(totalQ);
        LambdaQueryWrapper<Asset> onlineQ = new LambdaQueryWrapper<Asset>().eq(Asset::getStatus, "ONLINE");
        applyDataScope(onlineQ);
        long online = assetMapper.selectCount(onlineQ);
        long offline = total - online;
        return Map.of("total", total, "online", online, "offline", offline);
    }

    /**
     * 单机轻量摘要：只回属性 + 各类资产计数，不反序列化明细、不跨服务调用。
     * <p>
     * 存在的理由是性能：getAggregatedAssetDetail 会把每一条进程/端口/软件 JSON 逐个解析，
     * 再加三次事件查询与两次跨服务调用，实测 ~4s。智能问答需要秒级返回，
     * 且它要的只是"这台机器长什么样、有哪些面"，不需要 16 万字符的全量明细。
     */
    public Map<String, Object> getSummary(String agentId) {
        assertAgentVisible(agentId);
        Asset asset = assetMapper.selectOne(new LambdaQueryWrapper<Asset>().eq(Asset::getAgentId, agentId));
        if (asset == null) {
            throw new BusinessException("资产不存在");
        }

        Map<String, Integer> counts = new LinkedHashMap<>();
        // 走 SQL 聚合而不是 selectList：单台终端 ACTIVE 记录可达 17 万条（TRAFFIC/DNS 占绝大多数），
        // 拉回内存计数要 3.7 秒，聚合查询约 30ms。
        for (Map<String, Object> row : hostAssetRecordService.countActiveByType(agentId)) {
            Object type = row.get("assetType");
            Object cnt = row.get("cnt");
            if (type == null) {
                continue;
            }
            counts.put(String.valueOf(type), cnt instanceof Number n ? n.intValue() : 0);
        }

        AssetUser user = assetUserMapper.selectOne(
                new LambdaQueryWrapper<AssetUser>().eq(AssetUser::getAgentId, agentId));

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("agentId", asset.getAgentId());
        m.put("hostname", asset.getHostname());
        m.put("osType", asset.getOsType());
        m.put("osVersion", asset.getOsVersion());
        m.put("cpuArch", asset.getCpuArch());
        m.put("ipAddress", asset.getIpAddress());
        // APIPA(169.254)/回环/0.0.0.0 属于不可路由地址：保留原值供诊断，但给出提示文案，
        // 避免运维对着一个"看起来正常"的 IP 排查半天。null 表示地址正常。
        m.put("ipProblem", com.xdr.common.util.IpAddresses.describeProblem(asset.getIpAddress()));
        m.put("macAddress", asset.getMacAddress());
        m.put("status", asset.getStatus());
        m.put("agentVersion", asset.getAgentVersion());
        m.put("lastHeartbeat", asset.getLastHeartbeat());
        m.put("riskScore", asset.getRiskScore());
        m.put("department", asset.getDepartment());
        m.put("responsiblePerson", asset.getResponsiblePerson());
        m.put("username", user == null ? null : user.getUsername());
        m.put("counts", counts);
        return m;
    }

    /**
     * 单类型最近事件（流量 / DNS 标签页轮询专用）。
     *
     * 为什么单独开一个接口：DNS 标签页原来每 3 秒调一次 /details，
     * 而 /details 要跑进程/端口/软件/登录/流量/DNS 六次查询 + 威胁与基线两次远程调用，
     * 实测 7.5s；3 秒轮询等于请求永远叠着跑，页面反而一直转圈。
     * 这里只查一类、只取最近 limit 条，配合 (agent_id, asset_type, last_updated) 索引在 20ms 量级。
     */
    public List<Map<String, Object>> getRecentEvents(String agentId, String type, int limit) {
        assertAgentVisible(agentId);
        int capped = Math.min(Math.max(limit, 1), 300);
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (com.xdr.asset.model.HostAssetRecord record : hostAssetRecordService.getRecentEvents(agentId, type, capped)) {
            try {
                out.add(objectMapper.readValue(record.getAssetData(),
                        new TypeReference<Map<String, Object>>() {}));
            } catch (Exception ignored) {
                /* 单条脏数据不影响整页 */
            }
        }
        return out;
    }

    /**
     * 外联对端聚合（周期外联 / C2 心跳分析）。
     * <p>
     * 返回每个公网或内网对端在时间窗内出现的**采集批次数**、端口是否固定、每次连接数的波动范围，
     * 以及它占全部批次的比例。这些是判断"是否为固定周期外联"唯一可靠的依据：
     * 单次抽样明细看不出周期，全量明细又拉不动（单机 20 万条）。
     */
    public java.util.Map<String, Object> aggregateTrafficPeers(String agentId, int hours, int minBatches,
            int limit) {
        assertAgentVisible(agentId);
        int h = Math.min(Math.max(hours, 1), 168);
        int total = hostAssetRecordService.countTrafficBatches(agentId, h);
        List<Map<String, Object>> peers = hostAssetRecordService.aggregateTrafficPeers(agentId, h, minBatches, limit);
        java.util.Map<String, Object> pack = new java.util.LinkedHashMap<>();
        pack.put("hours", h);
        pack.put("totalBatches", total);
        pack.put("peers", peers);
        return pack;
    }

    /**
     * S-ASSET-002: 资产聚合详情 (Phase 2, 6, 11 & 15)
     */
    public AssetDetailDTO getAggregatedAssetDetail(String agentId, java.time.LocalDateTime startTime,
            java.time.LocalDateTime endTime) {
        assertAgentVisible(agentId);
        Asset asset = assetMapper.selectOne(new LambdaQueryWrapper<Asset>().eq(Asset::getAgentId, agentId));
        if (asset == null)
            throw new BusinessException("资产不存在");

        AssetDetailDTO detail = new AssetDetailDTO();
        detail.setBaseInfo(asset);

        // 获取用户信息
        detail.setAssetUser(assetUserMapper.selectOne(
                new LambdaQueryWrapper<AssetUser>().eq(AssetUser::getAgentId, agentId)));

        // 初始化列表
        detail.setProcesses(new ArrayList<>());
        detail.setPorts(new ArrayList<>());
        detail.setSoftwares(new ArrayList<>());
        detail.setUsbDevices(new ArrayList<>());
        detail.setLogins(new ArrayList<>());
        detail.setTraffic(new ArrayList<>());
        detail.setDnsQueries(new ArrayList<>());

        // 1. 获取基础库存快照 (PROCESS, NETWORK, SOFTWARE)
        //    用 getInventorySnapshot 而不是 getCurrentSnapshot：后者会把十几万条 TRAFFIC/DNS 一起捞出来，
        //    再在下面被 continue 掉，纯属白传（实测 7.5s → 数百毫秒）。
        List<com.xdr.asset.model.HostAssetRecord> inventoryRecords = hostAssetRecordService
                .getInventorySnapshot(agentId);
        for (com.xdr.asset.model.HostAssetRecord record : inventoryRecords) {
            String type = record.getAssetType();
            if ("USB".equals(type) || "LOGIN".equals(type) || "TRAFFIC".equals(type)) {
                continue; // Skip event assets here, they will be handled separately
            }
            try {
                Map<String, Object> data = objectMapper.readValue(record.getAssetData(), new TypeReference<Map<String, Object>>() {});
                switch (type) {
                    case "PROCESS" -> detail.getProcesses().add(data);
                    case "NETWORK" -> detail.getPorts().add(data);
                    case "SOFTWARE" -> detail.getSoftwares().add(data);
                }
            } catch (Exception e) {
                /* ignore */ }
        }

        // 2. 获取事件类资产的历史记录 (USB, LOGIN, TRAFFIC) - 如果有时间范围则全量取，否则取最近 N 条
        //    USB 自 v2.17 起按设备归并（一设备一行），50 条对多盘位工作站偏紧，
        //    这里单独放宽到 500 —— 归并后正常终端只有几十行，不会撑大响应。
        populateEventAssets(agentId, "USB", detail.getUsbDevices(), startTime, endTime, 500);
        populateEventAssets(agentId, "LOGIN", detail.getLogins(), startTime, endTime, 50);
        populateEventAssets(agentId, "TRAFFIC", detail.getTraffic(), startTime, endTime, 50);
        populateEventAssets(agentId, "DNS", detail.getDnsQueries(), startTime, endTime, 50);
        
        // 3. 风险聚合数据 (侧边栏动态化)
        try {
            List<Map<String, Object>> alerts = threatServiceClient.getActiveAlerts(agentId);
            detail.setActiveAlerts(alerts != null ? alerts.size() : 0);
            
            Map<String, Object> baselineStats = baselineServiceClient.getBaselineStatus(agentId);
            if (baselineStats != null && baselineStats.containsKey("details")) {
                Map<String, Integer> baselineDetails = objectMapper.convertValue(
                    baselineStats.get("details"), 
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Integer>>() {}
                );
                int deviations = 0;
                for (Integer count : baselineDetails.values()) {
                    if (count != null) deviations += count;
                }
                detail.setBaselineDeviations(deviations);
            } else {
                detail.setBaselineDeviations(0);
            }
        } catch (Exception e) {
            detail.setActiveAlerts(0);
            detail.setBaselineDeviations(0);
        }

        return detail;
    }

    private void populateEventAssets(String agentId, String type, List<Map<String, Object>> targetList,
            java.time.LocalDateTime startTime, java.time.LocalDateTime endTime, int recentLimit) {
        List<com.xdr.asset.model.HostAssetRecord> eventRecords;
        if (startTime != null && endTime != null) {
            // DB-side filtering by type
            eventRecords = hostAssetRecordService.findHistoryByQuery(agentId, type, startTime, endTime);
        } else {
            eventRecords = hostAssetRecordService.getRecentEvents(agentId, type, recentLimit);
        }

        for (com.xdr.asset.model.HostAssetRecord record : eventRecords) {
            try {
                Map<String, Object> data = objectMapper.readValue(record.getAssetData(), new TypeReference<Map<String, Object>>() {});
                // 归并后的记录：firstSeen 以库内首见时间为准（探针不维护）。
                // 注意不能用 putIfAbsent —— 旧数据里 firstSeen 键存在但值为 null，
                // putIfAbsent 只在键缺失时才写，会让页面上"首次插入"永远空白。
                if (record.getFirstSeen() != null) {
                    data.put("firstSeen", record.getFirstSeen().toString());
                }
                targetList.add(data);
            } catch (Exception e) {
                /* ignore */ }
        }
    }

    public List<com.xdr.asset.model.HostAssetRecord> getTimelineSnapshot(String agentId, LocalDateTime timestamp) {
        assertAgentVisible(agentId);
        if (timestamp == null) {
            return hostAssetRecordService.getCurrentSnapshot(agentId);
        }
        return hostAssetRecordService.getTimelineSnapshot(agentId, timestamp);
    }

    public List<com.xdr.asset.model.HostAssetRecord> getHistoryRecords(String agentId, String assetType,
            LocalDateTime startTime, LocalDateTime endTime) {
        assertAgentVisible(agentId);
        return hostAssetRecordService.findHistoryByQuery(agentId, assetType, startTime, endTime);
    }

    /** 获取入侵排查报告历史 */
    public List<Map<String, Object>> getIntrusionReports(String agentId) {
        assertAgentVisible(agentId);
        List<com.xdr.asset.model.HostAssetRecord> records = hostAssetRecordService.getRecentEvents(agentId, "INTRUSION_REPORT", 10);
        List<Map<String, Object>> reports = new ArrayList<>();
        for (com.xdr.asset.model.HostAssetRecord record : records) {
            try {
                Map<String, Object> data = objectMapper.readValue(record.getAssetData(), new TypeReference<Map<String, Object>>() {});
                reports.add(data);
            } catch (Exception e) { /* ignore */ }
        }
        return reports;
    }

    /** 触发深度取证扫描指令 */
    public void triggerForensics(String agentId) {
        // 取证会下发可执行指令到终端，越权触发等于让别人单位的机器被扫一遍
        assertAgentVisible(agentId);
        Map<String, Object> command = new java.util.HashMap<>();
        command.put("agentId", agentId);
        command.put("commandType", "INTRUSION_SCAN");
        command.put("commandData", "{}");

        try {
            restTemplate.postForEntity(policyServiceUrl + "/api/v1/policies/commands", command, Void.class);
        } catch (Exception e) {
            throw new BusinessException("下发深度取证指令失败");
        }
    }
}
