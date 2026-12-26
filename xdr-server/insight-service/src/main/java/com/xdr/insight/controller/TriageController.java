package com.xdr.insight.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.insight.mapper.TriageItemMapper;
import com.xdr.insight.model.TriageItem;
import com.xdr.insight.triage.TriageRunner;
import com.xdr.insight.triage.TriageScanner;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 研判工作台接口（insight-service 8008）。
 *
 * <p>这套接口服务的是"值班人员打开就要知道先看哪条"这个动作，
 * 所以队列接口默认按优先级倒序、未处置的排前面。
 *
 * <p>三个动作面的权限刻意区分开：
 * <ul>
 *   <li>读队列 —— 任何登录用户；</li>
 *   <li>触发扫描/研判 —— 只允许运维手动触发（网关侧限 manage 视角），
 *       因为它会消耗模型预算；</li>
 *   <li>处置（采纳/驳回）—— 任何登录用户，但必须记名，
 *       一致率指标靠这个记名才算得出来。</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/v1/insight/triage")
@RequiredArgsConstructor
public class TriageController {

    private final TriageItemMapper mapper;
    private final TriageScanner scanner;
    private final TriageRunner runner;

    /** 待研判队列：按「未处置优先 + 优先级倒序」 */
    @GetMapping("/queue")
    public ApiResponse<Map<String, Object>> queue(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        int safeSize = Math.min(Math.max(size, 1), 100);
        int offset = (Math.max(page, 1) - 1) * safeSize;
        List<TriageItem> rows = mapper.queue(offset, safeSize);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("records", rows);
        out.put("page", Math.max(page, 1));
        out.put("size", safeSize);
        out.put("pending", mapper.pendingCount());
        return ApiResponse.ok(out);
    }

    @GetMapping("/{id}")
    public ApiResponse<TriageItem> detail(@PathVariable String id) {
        TriageItem item = mapper.byId(id);
        if (item == null) {
            throw new IllegalArgumentException("研判项不存在：" + id);
        }
        return ApiResponse.ok(item);
    }

    /**
     * 人工处置。disposition 取 ACCEPTED（采纳机器结论）/ REJECTED（驳回）/ ESCALATED（升级处理）。
     * 记名是必须的——一致率靠这个名字追责与统计。
     */
    @PostMapping("/{id}/dispose")
    public ApiResponse<Map<String, Object>> dispose(
            @RequestHeader(value = "X-User-Id", required = false) String userId,
            @PathVariable String id,
            @RequestBody(required = false) Map<String, String> body) {
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException("缺少用户身份，无法记录处置人");
        }
        String disposition = body == null ? null : body.get("disposition");
        if (!List.of("ACCEPTED", "REJECTED", "ESCALATED").contains(disposition)) {
            throw new IllegalArgumentException("处置动作非法：" + disposition);
        }
        runner.dispose(id, disposition, userId, body.get("note"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("disposition", disposition);
        return ApiResponse.ok(out);
    }

    /** 头部统计：待处置量、按风险/处置分布、一致率、升级率 */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats(
            @RequestParam(defaultValue = "30") int days) {
        int d = Math.min(Math.max(days, 1), 365);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("byRisk", mapper.stats());
        out.put("pending", mapper.pendingCount());
        out.put("agreement", mapper.agreement(d));
        // 升级率：机器出了结论，人还是要自己动手的比例。
        // 这个数高说明功能没帮上忙——比一致率更能反映真实价值。
        out.put("escalated", mapper.escalatedCount(d));
        return ApiResponse.ok(out);
    }

    /** 手动触发扫描（不调模型，便宜） */
    @PostMapping("/scan")
    public ApiResponse<Map<String, Object>> scan() {
        int n = scanner.scan();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scanned", n);
        return ApiResponse.ok(out);
    }

    /**
     * 手动触发一批研判（调模型，贵）。
     * 单独暴露这个接口是为了演示和排障时不必等定时器，
     * 而不是给前端做"批量一键研判全库"的入口——那样会把预算一次打光。
     */
    @PostMapping("/run")
    public ApiResponse<Map<String, Object>> run() {
        int n = runner.runBatch();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("triaged", n);
        return ApiResponse.ok(out);
    }
}
