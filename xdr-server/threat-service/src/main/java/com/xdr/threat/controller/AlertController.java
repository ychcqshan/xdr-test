package com.xdr.threat.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.common.dto.PageResponse;
import com.xdr.threat.dto.AlertQuery;
import com.xdr.threat.model.Alert;
import com.xdr.threat.service.AlertService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@RequestMapping("/api/v1/alerts")
@RequiredArgsConstructor
public class AlertController {

    private final AlertService alertService;

    /** S-THR-012: 告警列表 */
    @GetMapping
    public ApiResponse<PageResponse<Alert>> listAlerts(AlertQuery query) {
        return ApiResponse.ok(alertService.listAlerts(query));
    }

    /**
     * S-THR-015: 按事件归并的告警视图。
     *
     * 条件与列表一致，但结果按 agent + 类型 + 标题聚合，
     * 每行附带出现次数与首末时间 —— 用来回答"同一问题反复出现"这类疑问。
     */
    @GetMapping("/groups")
    public ApiResponse<PageResponse<Map<String, Object>>> listGroups(AlertQuery query) {
        return ApiResponse.ok(alertService.listAlertGroups(query));
    }

    /**
     * S-THR-015 配套：某个事件下的全部明细告警。
     *
     * <h3>为什么参数是三个平铺字段而不是一个 groupId</h3>
     * 归并键是 {@code agent_id + threat_type + title} 三列的组合，数据库里没有
     * 现成的"事件 id"。给组合键造一个合成 id（哈希/编码）会引入一个新的一致性面：
     * 前端拼的 id 与后端解出来的必须完全一致，且标题里的特殊字符（逗号、竖线、中文标点）
     * 会让所有自制分隔符方案都有歧义。直接用三个参数最直白，也天然免疫分隔符问题。
     *
     * <h3>为什么还要收 AlertQuery</h3>
     * 用户在页面上带了筛选条件（级别 / 时间窗 / 终端等）看归并视图，
     * 那么事件详情也必须落在同一条件内，否则"列表写 193 次、详情点开 40 条"。
     * 筛选条件与归并键是 AND 关系。
     */
    @GetMapping("/groups/members")
    public ApiResponse<PageResponse<Alert>> listGroupMembers(
            AlertQuery query,
            @RequestParam String agentId,
            @RequestParam String threatType,
            @RequestParam String title) {
        return ApiResponse.ok(alertService.listGroupMembers(query, agentId, threatType, title));
    }

    /**
     * S-THR-013: 导出告警 CSV。
     *
     * 条件参数与列表完全一致（同一 AlertQuery 对象），且服务层复用同一套
     * buildQuery + applyDataScope —— 导出不得成为越权旁路。
     */
    @GetMapping("/export")
    public void export(AlertQuery query, jakarta.servlet.http.HttpServletResponse response)
            throws java.io.IOException {
        String csv = alertService.exportCsv(query);
        String fileName = "alert-ledger-" + java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")) + ".csv";

        response.setCharacterEncoding("UTF-8");
        response.setContentType("text/csv; charset=UTF-8");
        response.setHeader("Content-Disposition", "attachment; filename=\"" + fileName + "\"");
        response.setHeader("Access-Control-Expose-Headers", "Content-Disposition");
        response.getWriter().write(csv);
        response.getWriter().flush();
    }

    /**
     * S-THR-014: 批量改状态。
     *
     * 逐条校验可见性（越权项静默跳过并计数），返回 updated / skipped，
     * 前端必须把 skipped 展示出来，否则用户会以为全改了。
     */
    @PutMapping("/batch-status")
    public ApiResponse<Map<String, Object>> batchStatus(@RequestBody Map<String, Object> body) {
        @SuppressWarnings("unchecked")
        java.util.List<String> ids = (java.util.List<String>) body.get("ids");
        return ApiResponse.ok(alertService.batchUpdateStatus(
                ids,
                String.valueOf(body.getOrDefault("status", "")),
                String.valueOf(body.getOrDefault("operator", "")),
                body.get("comment") == null ? null : String.valueOf(body.get("comment"))));
    }

    /** 告警详情 */
    @GetMapping("/{id}")
    public ApiResponse<Alert> getAlert(@PathVariable String id) {
        return ApiResponse.ok(alertService.getAlert(id));
    }

    /** S-THR-004: 更新告警状态 */
    @PutMapping("/{id}/status")
    public ApiResponse<Alert> updateStatus(
            @PathVariable String id,
            @RequestBody Map<String, String> body) {
        return ApiResponse.ok(alertService.updateAlertStatus(
                id,
                body.get("status"),
                body.get("operator"),
                body.get("comment")));
    }

    /** 告警统计(仪表盘) */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> getStats() {
        return ApiResponse.ok(alertService.getStats());
    }

    /**
     * 按组织机构聚合的威胁排名（监管视角）。
     *
     * 替代原"全球威胁情报态势"：那张图没有真实数据源，属于装饰性占位。
     * 监管视角关心的是"哪些单位风险最集中、谁积压未处置"，
     * 这组数据直接从告警表按一级单位聚合即可得到。
     */
    @GetMapping("/stats/by-unit")
    public ApiResponse<java.util.List<Map<String, Object>>> rankByUnit() {
        return ApiResponse.ok(alertService.rankByUnit());
    }

    /** 执行针对性响应动作 (Phase 2) */
    @PostMapping("/{id}/respond")
    public ApiResponse<Void> executeResponse(
            @PathVariable String id,
            @RequestParam String operator) {
        alertService.executeResponse(id, operator);
        return ApiResponse.ok();
    }
}
