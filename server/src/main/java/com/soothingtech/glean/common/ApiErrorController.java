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
        Object statusAttr = request.getAttribute(RequestDispatcher.ERROR_STATUS_CODE);
        int status = statusAttr instanceof Integer value ? value : HttpStatus.INTERNAL_SERVER_ERROR.value();
        // 公共段没有更细的码，统一 E9001；状态码本身才是客户端该看的
        String code = ErrorCodes.BAD_REQUEST;
        String message = switch (status) {
            case 404 -> "接口不存在：" + request.getAttribute(RequestDispatcher.ERROR_REQUEST_URI);
            case 405 -> "请求方法不支持";
            default -> "请求处理失败";
        };
        return ResponseEntity.status(status).body(new ApiError(code, message));
    }
}
