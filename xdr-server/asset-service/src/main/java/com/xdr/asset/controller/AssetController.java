package com.xdr.asset.controller;

import com.xdr.asset.dto.AssetDetailDTO;
import com.xdr.asset.model.Asset;
import com.xdr.asset.model.AssetUser;
import com.xdr.asset.service.AssetService;
import com.xdr.common.dto.ApiResponse;
import com.xdr.common.dto.PageResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/assets")
@RequiredArgsConstructor
public class AssetController {

    private final AssetService assetService;
    private final com.xdr.asset.service.TopologyService topologyService;

    /**
     * S-ASSET-004: 资产列表(分页+搜索)
     *
     * 参数改为对象绑定：原先 8 个 String 位置参数，调用方"传错一格"编译期发现不了，
     * 只表现为筛选结果不对（与告警侧 AlertQuery 同一考虑）。
     * 新增 unit（跨级模糊）与 ipAddress（网段模糊）两个运维常用条件。
     */
    @GetMapping
    public ApiResponse<PageResponse<Asset>> listAssets(AssetService.AssetQuery query) {
        return ApiResponse.ok(assetService.listAssets(query));
    }

    /** S-ASSET-002: 资产详情 */
    @GetMapping("/{id}")
    public ApiResponse<Asset> getAsset(@PathVariable String id) {
        return ApiResponse.ok(assetService.getAssetDetail(id));
    }

    /** S-ASSET-002: 资产聚合详情 (Phase 2, 11 & 15) */
    @GetMapping("/{agentId}/details")
    public ApiResponse<AssetDetailDTO> getAssetDetails(
            @PathVariable String agentId,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) java.time.LocalDateTime startTime,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) java.time.LocalDateTime endTime) {
        return ApiResponse.ok(assetService.getAggregatedAssetDetail(agentId, startTime, endTime));
    }

    /** 仪表盘统计 */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> getStats() {
        return ApiResponse.ok(assetService.getStats());
    }

    /** 网络拓扑图 (Phase 2) */
    @GetMapping("/topology")
    public ApiResponse<com.xdr.asset.dto.GraphDTO> getTopology() {
        return ApiResponse.ok(topologyService.getNetworkTopology());
    }

    /**
     * S-ASSET-008: 资产用户信息上报（探针）与终端登记维护（运维页面）。
     *
     * 同一路径两种调用方，鉴权口径不同：
     *   - 探针（携带 X-Agent-Id）：只能写自己，路径里的 agentId 已被网关校验过，
     *     且写入的是自己在安装时配置的登记信息；
     *   - 用户（携带 X-User-Id）：必须能做数据权限校验，
     *     否则二级单位的账号可以直接改别的单位的归属，把终端"搬"到自己名下。
     * 因此这里把当前用户身份透传给服务层判断，不在 Controller 里分叉逻辑。
     */
    @PostMapping("/{agentId}/asset-user")
    public ApiResponse<Void> saveAssetUser(
            @PathVariable String agentId,
            @RequestBody AssetUser info,
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @RequestHeader(value = "X-Agent-Id", required = false) String agentHeaderId) {
        assetService.saveAssetUser(agentId, info, userId != null && !userId.isBlank(), agentHeaderId);
        return ApiResponse.ok();
    }

    /**
     * 单机轻量摘要（智能问答与列表悬停用）。
     * 与 /{agentId}/details 的区别：只回属性与各类计数，不返回明细，实测 <100ms。
     */
    @GetMapping("/{agentId}/summary")
    public ApiResponse<Map<String, Object>> getSummary(@PathVariable String agentId) {
        return ApiResponse.ok(assetService.getSummary(agentId));
    }

    /**
     * 单类型最近事件（流量 / DNS 标签页轮询用）。
     * 与 /{agentId}/details 的区别：只查一类、只回最近 N 条，实测 20ms 量级。
     */
    @GetMapping("/{agentId}/events")
    public ApiResponse<java.util.List<Map<String, Object>>> getRecentEvents(
            @PathVariable String agentId,
            @RequestParam(defaultValue = "DNS") String type,
            @RequestParam(defaultValue = "100") int limit) {
        return ApiResponse.ok(assetService.getRecentEvents(agentId, type, limit));
    }

    /**
     * 外联对端聚合：按采集批次统计每个对端的出现次数、端口是否固定、每次连接数波动。
     * 用于判断"是否存在固定周期外联（C2 心跳）"——抽样明细看不出周期，全量明细又拉不动。
     */
    @GetMapping("/{agentId}/traffic-peers")
    public ApiResponse<Map<String, Object>> trafficPeers(
            @PathVariable String agentId,
            @RequestParam(defaultValue = "24") int hours,
            @RequestParam(defaultValue = "3") int minBatches,
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(assetService.aggregateTrafficPeers(agentId, hours, minBatches, limit));
    }

    /** S-ASSET-010: 获取指定时间点的资产快照 (时光机) */
    @GetMapping("/{agentId}/timeline")
    public ApiResponse<java.util.List<com.xdr.asset.model.HostAssetRecord>> getAssetTimeline(
            @PathVariable String agentId,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) java.time.LocalDateTime timestamp) {
        return ApiResponse.ok(assetService.getTimelineSnapshot(agentId, timestamp));
    }

    /**
     * 资产台账批量导出（CSV，带 BOM，Excel 可直接打开）
     * 筛选条件与列表接口一致；传 ids 时导出勾选项，否则导出当前筛选下的全部资产。
     *
     * <p>参数必须与 {@code listAssets} **逐个对齐**：导出不走分页、直接吐全量，
     * 如果少了某个条件，就会出现「页面上筛出 3 台、导出却是 36 台」——
     * 导出的表格比界面能看到的多，是最难被发现的那类偏差。
     * 新增列表条件时，这里必须同批加上，否则就是一条静默的旁路。
     */
    @GetMapping("/export")
    public void exportAssets(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String osType,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String groupId,
            @RequestParam(required = false) String unitLevel1,
            @RequestParam(required = false) String unitLevel2,
            @RequestParam(required = false) String unit,
            @RequestParam(required = false) String ipAddress,
            @RequestParam(required = false) String responsiblePerson,
            @RequestParam(required = false) String ids,
            @RequestParam(defaultValue = "5000") int limit,
            jakarta.servlet.http.HttpServletResponse response) throws java.io.IOException {

        java.util.List<String> idList = new java.util.ArrayList<>();
        if (ids != null && !ids.isBlank()) {
            for (String s : ids.split(",")) {
                if (!s.isBlank()) {
                    idList.add(s.trim());
                }
            }
        }

        // 与列表共用同一个查询对象，条件只有 buildAssetQuery 一处实现
        com.xdr.asset.service.AssetService.AssetQuery q =
                new com.xdr.asset.service.AssetService.AssetQuery();
        q.setKeyword(keyword);
        q.setOsType(osType);
        q.setStatus(status);
        q.setGroupId(groupId);
        q.setUnitLevel1(unitLevel1);
        q.setUnitLevel2(unitLevel2);
        q.setUnit(unit);
        q.setIpAddress(ipAddress);
        q.setResponsiblePerson(responsiblePerson);

        java.util.List<Asset> assets = assetService.listForExport(q, idList, limit);

        String fileName = "asset-ledger-" + java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".csv";

        response.setCharacterEncoding("UTF-8");
        response.setContentType("text/csv; charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
        response.setHeader("Access-Control-Expose-Headers", "Content-Disposition");

        StringBuilder sb = new StringBuilder();
        // BOM：否则 Excel 打开中文列会乱码
        sb.append('\uFEFF');
        sb.append("主机名,AgentID,IP地址,MAC地址,操作系统,系统版本,架构,CPU型号,内存(GB),磁盘(GB),状态,部门,责任人,风险分,最近心跳\n");

        java.time.format.DateTimeFormatter dtf = java.time.format.DateTimeFormatter
                .ofPattern("yyyy-MM-dd HH:mm:ss");

        for (Asset a : assets) {
            sb.append(csv(a.getHostname())).append(',')
                    .append(csv(a.getAgentId())).append(',')
                    .append(csv(a.getIpAddress())).append(',')
                    .append(csv(a.getMacAddress())).append(',')
                    .append(csv(a.getOsType())).append(',')
                    .append(csv(a.getOsVersion())).append(',')
                    .append(csv(a.getCpuArch())).append(',')
                    .append(csv(a.getCpuModel())).append(',')
                    .append(gb(a.getMemoryTotal())).append(',')
                    .append(gb(a.getDiskTotal())).append(',')
                    .append(csv(a.getStatus())).append(',')
                    .append(csv(a.getDepartment())).append(',')
                    .append(csv(a.getResponsiblePerson())).append(',')
                    .append(a.getRiskScore() == null ? "" : a.getRiskScore()).append(',')
                    .append(a.getLastHeartbeat() == null ? "" : a.getLastHeartbeat().format(dtf))
                    .append('\n');
        }

        response.getWriter().write(sb.toString());
        response.getWriter().flush();
    }

    /** CSV 字段转义：含逗号/引号/换行时整体加引号，内部引号翻倍 */
    private String csv(String v) {
        if (v == null || v.isEmpty()) {
            return "\"\"";
        }
        String s = v.replace("\"", "\"\"");
        if (s.contains(",") || s.contains("\"") || s.contains("\n") || s.contains("\r")) {
            return "\"" + s + "\"";
        }
        return "\"" + s + "\"";
    }

    private String gb(Long bytes) {
        if (bytes == null || bytes <= 0) {
            return "";
        }
        return String.format("%.1f", bytes / 1024.0 / 1024 / 1024);
    }

    @GetMapping("/{agentId}/history")
    public ApiResponse<java.util.List<com.xdr.asset.model.HostAssetRecord>> getAssetHistory(
            @PathVariable String agentId,
            @RequestParam(required = false) String assetType,
            @RequestParam @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) java.time.LocalDateTime startTime,
            @RequestParam @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) java.time.LocalDateTime endTime) {
        return ApiResponse.ok(assetService.getHistoryRecords(agentId, assetType, startTime, endTime));
    }

    /** 获取终端入侵痕迹排查报告 */
    @GetMapping("/{agentId}/intrusion-reports")
    public ApiResponse<java.util.List<java.util.Map<String, Object>>> getIntrusionReports(@PathVariable String agentId) {
        return ApiResponse.ok(assetService.getIntrusionReports(agentId));
    }

    /** 触发深度取证扫描 */
    @PostMapping("/{agentId}/trigger-forensics")
    public ApiResponse<Void> triggerForensics(@PathVariable String agentId) {
        assetService.triggerForensics(agentId);
        return ApiResponse.ok();
    }
}
