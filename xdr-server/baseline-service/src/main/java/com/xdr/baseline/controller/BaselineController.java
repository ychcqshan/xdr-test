package com.xdr.baseline.controller;

import com.xdr.baseline.model.Baseline;
import com.xdr.baseline.model.BaselineItem;
import com.xdr.baseline.service.BaselineService;
import com.xdr.common.dto.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/baselines")
@RequiredArgsConstructor
public class BaselineController {

    private final BaselineService baselineService;

    /**
     * S-BL-010: 获取基线列表
     * page 不传或 <=0 时保持原行为返回全量数组（兼容脚本与旧调用方）；
     * page>0 时返回分页结构，供列表页使用。
     */
    @GetMapping
    public ApiResponse<Object> listBaselines(
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String unitLevel1,
            @RequestParam(required = false) String unitLevel2,
            @RequestParam(required = false) String unitLevel3,
            @RequestParam(required = false) String unitLevel4,
            @RequestParam(required = false) String responsiblePerson,
            @RequestParam(required = false) String agentId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String unit,
            @RequestParam(required = false)
            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME)
            java.time.LocalDateTime startTime,
            @RequestParam(required = false)
            @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME)
            java.time.LocalDateTime endTime,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        if (page > 0) {
            return ApiResponse.ok(baselineService.listBaselinesPage(type, unitLevel1, unitLevel2,
                    unitLevel3, unitLevel4, responsiblePerson, agentId, status,
                    startTime, endTime, unit, page, size));
        }
        return ApiResponse.ok(baselineService.listBaselines(type, unitLevel1, unitLevel2, unitLevel3,
                unitLevel4, responsiblePerson));
    }

    /** S-BL-001/002/003: 启动基线学习 */
    @PostMapping("/{agentId}/{type}/learn")
    public ApiResponse<Baseline> startLearning(
            @PathVariable String agentId,
            @PathVariable String type,
            @RequestParam(defaultValue = "168") int durationHours) {
        return ApiResponse.ok(baselineService.startLearning(agentId, type, durationHours));
    }

    /**
     * S-BL-009: 立即完结学习并成稿。
     *
     * 返回真实结果：采样几轮、收了多少项、成稿几条、没成稿的原因。
     * 原实现返回 void，接口永远 200，前端看不出"什么也没发生"。
     */
    @PostMapping("/{agentId}/{type}/learn/complete")
    public ApiResponse<Map<String, Object>> completeLearning(
            @PathVariable String agentId,
            @PathVariable String type) {
        return ApiResponse.ok(baselineService.learnFromHistory(agentId, type));
    }

    /** 学习进度：已采样轮次与收进来的项数，供页面显示「学习中」的真实状态 */
    @GetMapping("/{agentId}/{type}/learning")
    public ApiResponse<Map<String, Object>> learningProgress(
            @PathVariable String agentId,
            @PathVariable String type) {
        return ApiResponse.ok(baselineService.getLearningProgress(agentId, type));
    }

    /** S-BL-004: 导入当前系统为基线 */
    @PostMapping("/{agentId}/{type}/import")
    public ApiResponse<Baseline> importBaseline(
            @PathVariable String agentId,
            @PathVariable String type,
            @RequestBody List<Map<String, Object>> items) {
        return ApiResponse.ok(baselineService.importBaseline(agentId, type, items));
    }

    /** S-BL-008: 基线比对 */
    @PostMapping("/{agentId}/{type}/compare")
    public ApiResponse<Map<String, Object>> compare(
            @PathVariable String agentId,
            @PathVariable String type,
            @RequestBody List<Map<String, Object>> currentData) {
        return ApiResponse.ok(baselineService.compare(agentId, type, currentData));
    }

    /** S-BL-007: 审核基线(通过) */
    @PostMapping("/{agentId}/{type}/approve")
    public ApiResponse<Baseline> approve(
            @PathVariable String agentId,
            @PathVariable String type) {
        return ApiResponse.ok(baselineService.approveBaseline(agentId, type));
    }

    /** 查询基线 */
    @GetMapping("/{agentId}/{type}")
    public ApiResponse<Baseline> getBaseline(
            @PathVariable String agentId,
            @PathVariable String type) {
        return ApiResponse.ok(baselineService.getBaseline(agentId, type));
    }

    /** 查询基线项列表 */
    @GetMapping("/{baselineId}/items")
    public ApiResponse<List<BaselineItem>> getItems(@PathVariable String baselineId) {
        return ApiResponse.ok(baselineService.getBaselineItems(baselineId));
    }

    /** S-BL-005: 复制基线 (Phase 2) */
    @PostMapping("/copy")
    public ApiResponse<Baseline> copyBaseline(
            @RequestParam String sourceAgentId,
            @RequestParam String targetAgentId,
            @RequestParam String type) {
        return ApiResponse.ok(baselineService.copyBaseline(sourceAgentId, targetAgentId, type));
    }

    /** S-BL-006: 手动维护基线条目 (Phase 2) */
    @PostMapping("/{agentId}/{type}/items/manual")
    public ApiResponse<Void> addManualItem(
            @PathVariable String agentId,
            @PathVariable String type,
            @RequestBody Map<String, Object> itemData) {
        baselineService.addManualItem(agentId, type, itemData);
        return ApiResponse.ok();
    }

    /** S-BL-011: 获取指定 Agent 的基线统计信息 (用于安全评分) */
    @GetMapping("/stats/{agentId}")
    public ApiResponse<Map<String, Object>> getBaselineStats(@PathVariable String agentId) {
        return ApiResponse.ok(baselineService.getBaselineStats(agentId));
    }

    // ==================== 全网模板基线 ====================

    /**
     * 把某台终端的生效基线提升为全网模板。
     * 之后所有没建本地基线的终端都会自动按模板比对，并在首次上报时落地一条本地基线。
     */
    @PostMapping("/{baselineId}/promote")
    public ApiResponse<Baseline> promoteToTemplate(@PathVariable String baselineId) {
        return ApiResponse.ok(baselineService.promoteToTemplate(baselineId));
    }

    /** 当前全网模板列表 */
    @GetMapping("/templates")
    public ApiResponse<List<Baseline>> listTemplates() {
        return ApiResponse.ok(baselineService.listTemplates());
    }

    /** 取消某类型的全网模板；已落地到终端的本地基线保留，不会被连带删除 */
    @DeleteMapping("/templates/{type}")
    public ApiResponse<Void> removeTemplate(@PathVariable String type) {
        baselineService.removeTemplate(type);
        return ApiResponse.ok();
    }

    // ==================== Agent 快照闭环 ====================

    /**
     * Agent 查询当前生效的基线类型，用于判断需要上报哪些快照。
     * 路径用 active/ 前缀，避免与 /{agentId}/{type} 产生歧义。
     */
    @GetMapping("/active/{agentId}")
    public ApiResponse<Map<String, Object>> getActiveTypes(@PathVariable String agentId) {
        return ApiResponse.ok(baselineService.getActiveTypes(agentId));
    }

    /**
     * Agent 上报全量快照，由服务端统一比对、落库并按需生成告警。
     * body 为当前状态的条目数组，与 /compare 保持一致。
     */
    @PostMapping("/snapshot/{agentId}/{type}")
    public ApiResponse<Map<String, Object>> snapshot(
            @PathVariable String agentId,
            @PathVariable String type,
            @RequestBody List<Map<String, Object>> items) {
        return ApiResponse.ok(baselineService.snapshotCompare(agentId, type, items));
    }

    /** 最近的比对记录，用于偏差趋势与 Visual Diff */
    @GetMapping("/diffs/{agentId}")
    public ApiResponse<List<com.xdr.baseline.model.BaselineDiff>> listDiffs(
            @PathVariable String agentId,
            @RequestParam(required = false) String type,
            @RequestParam(defaultValue = "20") int limit) {
        return ApiResponse.ok(baselineService.listDiffs(agentId, type, limit));
    }
}
