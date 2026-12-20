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

    private Object orElse(String preferred, Object fallback) {
        return (preferred != null && !preferred.isBlank()) ? preferred : fallback;
    }
}
