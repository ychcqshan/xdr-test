package com.xdr.common.exception;

import com.xdr.common.dto.ApiResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * 全局异常处理
 *
 * 客户端问题必须归到 4xx：原先只兜底 Exception→500，导致
 * 「请求体不是合法 JSON」和「路径根本不存在」都报 500，
 * 监控上看是服务故障，实际是调用方写错了，排查方向会被带偏。
 *
 * <h3>为什么 BusinessException 的 HTTP 状态码要跟着业务码走</h3>
 * 原先这个处理器用 {@code @ResponseStatus(BAD_REQUEST)} 硬写 400，
 * 而 {@code BusinessException} 里带着 403 / 404 / 503 这类语义码。
 * 结果是「仅管理员可操作」返回 HTTP 400、body 里却是 code=403：
 * <ul>
 *   <li>前端按 HTTP 状态判断时看到 400，会当成"参数错了"而不是"没权限"，
 *       于是不提示权限问题，用户只会觉得点了没反应；</li>
 *   <li>监控/告警按状态码聚合时，越权尝试和真正的参数错误混在同一条曲线上，
 *       攻击探测淹没在噪声里；</li>
 *   <li>探针侧 401 会触发重新注册、5xx 会触发退避重试，状态码错了重试策略就错了。</li>
 * </ul>
 * 所以这里改成从异常对象取状态码，取不到合法值时才退回 400。
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BusinessException.class)
    public ResponseEntity<ApiResponse<?>> handleBusinessException(BusinessException e) {
        log.warn("业务异常: {} {}", e.getCode(), e.getMessage());
        // 必须用 resolve() 而不是 valueOf()：valueOf 只认 Spring 已注册的标准码，
        // 传入 599 这类未注册值会抛 IllegalArgumentException，
        // 于是"返回业务错误"变成"处理器自己崩了"，客户端收到 500，比原来更难排查。
        HttpStatus status = HttpStatus.resolve(e.getCode());
        // 必须排除 2xx/3xx：resolve(200) 会返回 OK，于是"抛了异常"却回 HTTP 200 + 错误体，
        // 前端与探针都会把它当成成功（探针 200 就不再重试，数据静默丢失）。
        if (status == null || !status.isError()) {
            status = HttpStatus.BAD_REQUEST;
        }
        return ResponseEntity.status(status).body(ApiResponse.error(e.getCode(), e.getMessage()));
    }

    @ExceptionHandler(UnauthorizedException.class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    public ApiResponse<?> handleUnauthorizedException(UnauthorizedException e) {
        return ApiResponse.error(401, e.getMessage());
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<?> handleUnreadableBody(HttpMessageNotReadableException e) {
        log.warn("请求体解析失败: {}", e.getMessage());
        return ApiResponse.error(400, "请求体格式错误，请检查 JSON 语法与字段类型");
    }

    @ExceptionHandler(HttpMediaTypeNotSupportedException.class)
    @ResponseStatus(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
    public ApiResponse<?> handleUnsupportedMediaType(HttpMediaTypeNotSupportedException e) {
        return ApiResponse.error(415, "不支持的 Content-Type: " + e.getContentType());
    }

    @ExceptionHandler({MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ApiResponse<?> handleBadParameter(Exception e) {
        log.warn("请求参数非法: {}", e.getMessage());
        return ApiResponse.error(400, "请求参数缺失或类型错误");
    }

    @ExceptionHandler({NoResourceFoundException.class, NoHandlerFoundException.class})
    @ResponseStatus(HttpStatus.NOT_FOUND)
    public ApiResponse<?> handleNotFound(Exception e) {
        return ApiResponse.error(404, "接口不存在");
    }

    @ExceptionHandler(Exception.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public ApiResponse<?> handleException(Exception e) {
        log.error("系统异常", e);
        return ApiResponse.error(e.getClass().getSimpleName() + ": " + e.getMessage());
    }
}
