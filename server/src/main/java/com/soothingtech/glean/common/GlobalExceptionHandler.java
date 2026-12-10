package com.soothingtech.glean.common;

import jakarta.validation.ConstraintViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;

@RestControllerAdvice
public class GlobalExceptionHandler {

    @ExceptionHandler(BizException.class)
    public ResponseEntity<ApiError> onBiz(BizException e) {
        return ResponseEntity.status(e.getStatus()).body(new ApiError(e.getCode(), e.getMessage()));
    }

    /**
     * 唯一约束/外键冲突统一转 409，避免漏出未映射的 500（评审 B2 实测）。
     * 典型场景：并发重排同一任务撞 uq_plan_task_current。
     */
    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
    public ResponseEntity<ApiError> onIntegrity(org.springframework.dao.DataIntegrityViolationException e) {
        return ResponseEntity.status(409)
                .body(new ApiError(ErrorCodes.VERSION_CONFLICT, "数据冲突，请刷新后重试"));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<ApiError> onTooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(413)
                .body(new ApiError(ErrorCodes.ATTACHMENT_TOO_LARGE, "文件过大，请压缩后重试"));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiError> onInvalid(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .findFirst()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .orElse("参数不合法");
        return ResponseEntity.badRequest()
                .body(new ApiError(ErrorCodes.BAD_REQUEST, message));
    }

    /**
     * 路径/查询参数类型不匹配（如 `limit=abc`、非 UUID 的 id）：转 400 + E9001，
     * 避免返回 400 空 body 破坏 `{code,message}` 信封（评审 P76-2）。
     */
    @ExceptionHandler(org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiError> onTypeMismatch(
            org.springframework.web.method.annotation.MethodArgumentTypeMismatchException e) {
        return ResponseEntity.badRequest()
                .body(new ApiError(ErrorCodes.BAD_REQUEST, "参数格式不正确：" + e.getName()));
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiError> onConstraint(ConstraintViolationException e) {
        String message = e.getConstraintViolations().stream()
                .findFirst()
                .map(v -> v.getMessage())
                .orElse("参数不合法");
        return ResponseEntity.badRequest()
                .body(new ApiError(ErrorCodes.BAD_REQUEST, message));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingServletRequestParameterException.class})
    public ResponseEntity<ApiError> onUnreadable(Exception e) {
        return ResponseEntity.badRequest()
                .body(new ApiError(ErrorCodes.BAD_REQUEST, "请求格式或参数不合法"));
    }
}