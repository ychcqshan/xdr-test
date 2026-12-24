package com.xdr.asset.controller;

import com.xdr.asset.dto.SyncAssetRequest;
import com.xdr.asset.service.AssetService;
import com.xdr.asset.service.HostAssetRecordService;
import com.xdr.common.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/assets/internal")
@RequiredArgsConstructor
public class HostAssetRecordController {

    private final HostAssetRecordService hostAssetRecordService;
    private final AssetService assetService;

    /** Internal API for threat-service to push asset snapshots */
    @PostMapping("/sync")
    public ApiResponse<Void> syncAssets(@RequestBody SyncAssetRequest request) {
        hostAssetRecordService.syncAssets(request);
        return ApiResponse.ok();
    }

    /** Internal API for threat-service to push raw un-extracted event data */
    @PostMapping("/sync_raw")
    public ApiResponse<Void> syncRawAssets(@RequestBody java.util.Map<String, Object> request) {
        String agentId = (String) request.get("agentId");
        String assetType = (String) request.get("assetType");
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> data = (java.util.Map<String, Object>) request.get("data");
        
        if (agentId != null && assetType != null && data != null) {
            hostAssetRecordService.processRawEventData(agentId, assetType, data);
        }
        return ApiResponse.ok();
    }

    /** S-ASSET-010: 获取指定时间点的资产快照 (Time-travel) */
    @GetMapping("/timeline")
    public ApiResponse<java.util.List<com.xdr.asset.model.HostAssetRecord>> getTimeline(
            @RequestParam String agentId,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) java.time.LocalDateTime timestamp) {
        if (timestamp == null) {
            return ApiResponse.ok(hostAssetRecordService.getCurrentSnapshot(agentId));
        }
        return ApiResponse.ok(hostAssetRecordService.getTimelineSnapshot(agentId, timestamp));
    }

    /**
     * 内部接口：按 agentId 取资产归属（IP / 四级单位 / 责任人）。
     *
     * threat-service 生成告警时用它回填，避免告警列表里"所属单位/责任人"整列为空。
     * 归属信息分落两处：IP 与一二级单位在 asset 表；三四级单位与使用人在 asset_user 表。
     * 这里一次合成返回，调用方不需要知道内部拆表。
     */
    @GetMapping("/owner/{agentId}")
    public ApiResponse<java.util.Map<String, Object>> getOwner(@PathVariable String agentId) {
        java.util.Map<String, Object> owner = new java.util.HashMap<>();
        com.xdr.asset.model.Asset asset = assetService.findByAgentId(agentId);
        com.xdr.asset.model.AssetUser user = assetService.findUserByAgentId(agentId);

        if (asset != null) {
            owner.put("ipAddress", asset.getIpAddress());
            owner.put("unitLevel1", asset.getUnitLevel1());
            owner.put("unitLevel2", asset.getUnitLevel2());
            owner.put("responsiblePerson", asset.getResponsiblePerson());
            owner.put("hostname", asset.getHostname());
        }
        if (user != null) {
            // asset_user 的值更权威：登记窗口填的就是这两级，覆盖 asset 表的补拷值
            owner.put("unitLevel1", orElse(user.getUnitLevel1(), owner.get("unitLevel1")));
            owner.put("unitLevel2", orElse(user.getUnitLevel2(), owner.get("unitLevel2")));
            owner.put("unitLevel3", user.getUnitLevel3());
            owner.put("unitLevel4", user.getUnitLevel4());
            owner.put("department", user.getDepartment());
            owner.put("responsiblePerson", orElse(user.getUsername(), owner.get("responsiblePerson")));
        }
        return ApiResponse.ok(owner);
    }

    /**
     * 内部接口：按单位关键词反查终端 agentId 列表。
     *
     * <h3>为什么需要这个接口</h3>
     * 告警表虽然有 unit_level1..4 四列，但只在**告警入库那一刻**由 applyOwner 写入。
     * 存量告警（以及"先报事件、后登记单位"的终端）这些列一直是空，
     * 于是在告警页按单位筛选永远筛不到——条件看起来有、用起来没效果。
     *
     * <p>把归属冗余回填到 alert 表要改历史数据、还要处理单位变更后的同步，
     * 代价大且容易长期不一致。改成查询时反查：按单位命中哪些终端，再用 agent_id IN (...) 收窄，
     * 单位口径始终以资产库为唯一真相。
     *
     * @param unit 任一单位的模糊片段，四级单位 + 部门各试一次取并集
     */
    @GetMapping("/agents/by-unit")
    public ApiResponse<java.util.List<String>> agentsByUnit(@RequestParam String unit) {
        return ApiResponse.ok(assetService.findAgentIdsByUnit(unit));
    }

    /**
     * 内部接口：按 IP 片段反查终端 agentId（供 threat-service 的 IP 筛选使用）。
     *
     * <h3>为什么需要这个接口</h3>
     * 与 {@code /agents/by-unit} 完全同源的问题：告警表的 ip_address 只在
     * **告警入库那一刻**由 applyOwner 写入，存量告警这一列全是 NULL。
     * 而列表展示时 backfillOwners 会把资产库的 IP 补进内存对象，
     * 于是界面上每行都显示 IP、按 IP 一筛却是 0 条 ——
     * 展示口径与筛选口径不一致，用户会直接判定筛选是假的。
     *
     * <p>单位字段当初就是用「反查 agentId + agent_id IN (...)」修的，IP 漏了。
     * 这里补齐，让两条筛选走同一套机制。
     *
     * @param ip IP 或网段片段（如 {@code 192.168.1.}），模糊匹配
     */
    @GetMapping("/agents/by-ip")
    public ApiResponse<java.util.List<String>> agentsByIp(@RequestParam String ip) {
        return ApiResponse.ok(assetService.findAgentIdsByIp(ip));
    }

    /**
     * 内部接口：批量取多台终端的归属（IP / 四级单位 / 责任人）。
     *
     * <h3>为什么需要批量版</h3>
     * 告警列表一页 20 条，逐条打 {@code /owner/{agentId}} 就是 20 次跨服务往返。
     * 更关键的是**展示口径不一致**：筛选走的是「资产库反查」（按单位能筛出 233 条），
     * 而列表里的单位列读的是 alert 表自己的四列——那些列只在告警入库那一刻写入，
     * 存量告警全是空。于是用户看到的是「筛出来 233 条，但每行单位都写着未登记」，
     * 会直接判定功能坏了。这里一次性把一页的归属补齐，让筛选口径与展示口径合一。
     *
     * @param agentIds 逗号分隔的 agentId，单次上限 200（一页最多 200 条）
     */
    @GetMapping("/owners")
    public ApiResponse<java.util.Map<String, java.util.Map<String, Object>>> owners(
            @RequestParam String agentIds) {
        java.util.Map<String, java.util.Map<String, Object>> out = new java.util.LinkedHashMap<>();
        if (agentIds == null || agentIds.isBlank()) {
            return ApiResponse.ok(out);
        }
        java.util.List<String> ids = new java.util.ArrayList<>();
        for (String s : agentIds.split(",")) {
            String v = s.trim();
            if (!v.isEmpty()) {
                ids.add(v);
            }
            if (ids.size() >= 200) {
                break;
            }
        }
        if (ids.isEmpty()) {
            return ApiResponse.ok(out);
        }
        out.putAll(assetService.findOwnersByAgentIds(ids));
        return ApiResponse.ok(out);
    }

    private Object orElse(String preferred, Object fallback) {
        return (preferred != null && !preferred.isBlank()) ? preferred : fallback;
    }
}
