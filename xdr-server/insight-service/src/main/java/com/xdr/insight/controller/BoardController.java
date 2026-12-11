package com.xdr.insight.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.common.exception.UnauthorizedException;
import com.xdr.insight.service.BoardService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 运营分析看板（管理视图 / 运营视图）。
 *
 * 与问答共用同一批只读接口，区别只是"一次取一批、在服务端先聚合好"。
 * 身份仍取网关透传的 X-User-Id：看板是全员可见的组织态势，但接口不能匿名访问。
 */
@RestController
@RequestMapping("/api/v1/insight/board")
@RequiredArgsConstructor
public class BoardController {

    private final BoardService boardService;

    /** 管理视图：态势结论、KPI、部门排名、合规达标、运营效能、重点事件、待决策事项 */
    @GetMapping("/manage")
    public ApiResponse<Map<String, Object>> manage(
            @RequestHeader(value = "X-User-Id", required = false) String userId) {
        requireUser(userId);
        return ApiResponse.ok(boardService.manage());
    }

    /** 运营视图：班次进度、今日待办队列、处置工作台、误报治理、值班交接 */
    @GetMapping("/ops")
    public ApiResponse<Map<String, Object>> ops(
            @RequestHeader(value = "X-User-Id", required = false) String userId) {
        requireUser(userId);
        return ApiResponse.ok(boardService.ops());
    }

    private String requireUser(String userId) {
        if (userId == null || userId.isBlank()) {
            throw new UnauthorizedException("缺少用户身份（请通过网关访问）");
        }
        return userId;
    }
}
