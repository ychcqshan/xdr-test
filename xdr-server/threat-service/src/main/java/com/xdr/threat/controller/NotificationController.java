package com.xdr.threat.controller;

import com.xdr.common.dto.ApiResponse;
import com.xdr.threat.service.NotificationService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 通知中心接口。
 *
 * <p>只有读接口：通知是派生视图（见 {@link NotificationService} 的类注释），
 * 没有"已读"状态可写，所以没有 PUT/POST。
 * 如果将来引入独立通知表并支持已读，那时再加写接口——不要现在编一个假接口出来。
 *
 * <p>放在 threat-service 而不是新起一个服务：数据源（alert / detection）都在这个库里，
 * 单独起服务只能靠跨服务 HTTP 回查，白白多一跳和一份数据权限透传的复杂度。
 */
@RestController
@RequestMapping("/api/v1/notifications")
@RequiredArgsConstructor
public class NotificationController {

    private final NotificationService notificationService;

    /**
     * 最近通知列表（未处置的高危告警 + 未研判的检测发现）。
     *
     * @param limit 默认 20，服务端夹在 1..100
     */
    @GetMapping
    public ApiResponse<Map<String, Object>> recent(
            @RequestParam(required = false) Integer limit) {
        return ApiResponse.ok(notificationService.recent(limit));
    }

    /**
     * 仅未读数，供顶栏红点轮询。
     *
     * <p>独立接口而不是让前端从列表里数：顶栏每 60 秒问一次，只需要一个数字；
     * 让红点去拉 20 条完整数据（含 description、route）是明显的浪费。
     */
    @GetMapping("/unread")
    public ApiResponse<Map<String, Object>> unread() {
        return ApiResponse.ok(notificationService.unreadCount());
    }
}
