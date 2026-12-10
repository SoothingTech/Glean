package com.soothingtech.glean.common;

import jakarta.servlet.RequestDispatcher;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.webmvc.error.ErrorController;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 统一错误信封（{code,message}）。
 *
 * <p>为什么需要：`/error` 重派如果直接交给默认实现，会返回 Spring 的白板 JSON
 * （`timestamp/status/error/path`），与全站 `{code,message}` 契约不一致；
 * 更糟的是它此前被安全链拦成 401（见 SecurityConfig 里 ERROR dispatch 放行）。
 *
 * <p>只处理**没有业务异常对应**的状态（404、405 等）；业务异常仍由
 * {@link GlobalExceptionHandler} 负责。
 */
@RestController
public class ApiErrorController implements ErrorController {

    @RequestMapping("/error")
    public ResponseEntity<ApiError> error(HttpServletRequest request) {
        // 只用于容器错误重派，不接受业务数据
        Object statusAttr = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        int status = statusAttr instanceof Integer value ? value : HttpStatus.INTERNAL_SERVER_ERROR.value();
        if (status >= 500) {
            // 未预期异常：不能把类名/栈回给客户端
            return ResponseEntity.status(status)
                    .body(new ApiError(ErrorCodes.INTERNAL_ERROR, "服务内部错误，请稍后重试"));
        }
        if (status == HttpStatus.FORBIDDEN.value()) {
            return ResponseEntity.status(status)
                    .body(new ApiError(ErrorCodes.FORBIDDEN, "没有权限访问该资源"));
        }
        String message = switch (status) {
            case 404 -> "接口不存在：" + safeUri(request);
            case 405 -> "请求方法不支持";
            case 413 -> "请求体过大";
            default -> "请求处理失败（" + status + "）";
        };
        return ResponseEntity.status(status).body(new ApiError(ErrorCodes.BAD_REQUEST, message));
    }

    /**
     * 回显 URI 但做清洗：去掉控制字符并截断。
     * 它来自请求行、属于外部输入，最终会进 toast 展示。
     */
    private static String safeUri(HttpServletRequest request) {
        Object attr = request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
        String raw = attr == null ? "" : String.valueOf(attr);
        String cleaned = raw.replaceAll("[\\p{Cntrl}]", "").trim();
        if (cleaned.isEmpty()) {
            return "/";
        }
        return cleaned.length() > 120 ? cleaned.substring(0, 120) + "…" : cleaned;
    }
}