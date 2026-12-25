package com.xdr.threat.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.common.dto.PageResponse;
import com.xdr.common.datascope.DataScope;
import com.xdr.threat.dto.DetectionQuery;
import com.xdr.threat.model.Detection;
import com.xdr.threat.service.DetectionService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 检测发现（只检测不告警）。
 *
 * <h3>路由为什么挂在 /api/v1/detections 而不是 /api/v1/alerts 下</h3>
 * 挂到 alerts 下会让前端两套 API 混在一个模块里，且很容易被后来人
 * 顺手复用到告警的批量处置、导出、统计上——而那些接口会真的触发
 * 通知与终端处置。独立路径是最省事的边界。
 *
 * <h3>为什么没有 POST 入口</h3>
 * 检测发现由探针经 {@code POST /api/v1/events}（eventType=DETECT）上报，
 * 不在这个控制器上暴露写入。探针只需要一个白名单端点，
 * 多开一个写入口就多一处需要校验 agentId 归属的地方。
 */
@RestController
@RequestMapping("/api/v1/detections")
@RequiredArgsConstructor
public class DetectionController {

    private final DetectionService detectionService;

    /** 列表：支持终端 / 规则 / 等级 / 状态 / 单位 / 关键词 / 时间范围 */
    @GetMapping
    public ApiResponse<PageResponse<Detection>> list(DetectionQuery query) {
        return ApiResponse.ok(detectionService.list(query));
    }

    /** 统计：按等级、状态、规则、终端聚合（看板用） */
    @GetMapping("/stats")
    public ApiResponse<Map<String, Object>> stats() {
        return ApiResponse.ok(detectionService.stats());
    }

    /**
     * 详情：含完整进程链，用于研判页展开。
     *
     * 路径变量用 {id}（数据库主键），不是 agentId —— 与告警详情同口径。
     * 前端若误传 agentId 会收到"检测发现不存在"，这是刻意的：
     * 让口径错误立刻暴露，而不是悄悄返回某个终端的随机一条。
     */
    @GetMapping("/{id}")
    public ApiResponse<Detection> get(@PathVariable String id) {
        return ApiResponse.ok(detectionService.get(id));
    }

    /**
     * 研判：CONFIRMED（确认威胁）/ DISMISSED（误报）/ NEW（重新打开）。
     *
     * operator 从请求体取而不是从 param：这个名字会写进 handled_by 落库，
     * 放 param 容易被前端拼成"当前登录人"之外的东西（例如有人手改 URL）。
     * 更稳的做法是取网关透传的 X-User-Name，但那需要前端在没登录的情况下
     * 也能调这个接口——本接口一律要求用户令牌，所以从会话头取更可靠。
     */
    @PutMapping("/{id}/review")
    public ApiResponse<Detection> review(
            @PathVariable String id,
            @RequestBody Map<String, String> body,
            @RequestHeader(value = "X-User-Name", required = false) String headerUser,
            @RequestHeader(value = "X-User-Id", required = false) String headerUserId) {
        // 优先用网关注入的身份：它是可信来源，请求体里的 operator 只是直连调试时的回退
        String operator = headerUser != null && !headerUser.isBlank() ? headerUser
                : headerUserId != null && !headerUserId.isBlank() ? headerUserId
                        : body.getOrDefault("operator", "unknown");
        return ApiResponse.ok(detectionService.review(
                id, body.get("status"), body.get("remark"), operator));
    }

    /**
     * 当前登录人可见范围（前端用来决定是否显示单位筛选、以及页头提示）。
     *
     * 为什么不复用其他接口的返回：数据权限的口径只该有一个来源（DataScope），
     * 前端需要知道"我是不是全网视角"才能正确解释"为什么这里只有几条"。
     * 让前端自己猜（比如按角色名判断）会在角色改名后静默错。
     */
    @GetMapping("/scope")
    public ApiResponse<Map<String, Object>> scope() {
        DataScope s = DataScope.current();
        return ApiResponse.ok(Map.of(
                "unrestricted", s.isUnrestricted(),
                "level", s.getLevel(),
                "unit1", s.getUnit1() == null ? "" : s.getUnit1(),
                "unit2", s.getUnit2() == null ? "" : s.getUnit2(),
                "unit3", s.getUnit3() == null ? "" : s.getUnit3(),
                "unit4", s.getUnit4() == null ? "" : s.getUnit4()));
    }
}
