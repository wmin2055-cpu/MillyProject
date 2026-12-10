package com.mailops.demo.api;

import com.mailops.demo.auth.AuthException;
import com.mailops.demo.mail.TemplatePlaceholderException;
import com.mailops.demo.service.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一错误响应（架构方案 9）：{ code, message, traceId }。
 *
 * 401 未登录 / 403 越权（过滤器层处理）/ 409 状态冲突 / 422 参数校验 / 429 限流 / 500 内部错误。
 * 500 不暴露堆栈，只写日志。
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<Map<String, Object>> handleApi(ApiException e) {
        Map<String, Object> body = base(e.code(), e.getMessage());
        if (e.errors() != null && !e.errors().isEmpty()) {
            body.put("errors", e.errors());
        }
        return ResponseEntity.status(e.status()).body(body);
    }

    @ExceptionHandler(AuthException.class)
    public ResponseEntity<Map<String, Object>> handleAuth(AuthException e) {
        return ResponseEntity.status(e.httpStatus()).body(base(e.code(), e.getMessage()));
    }

    @ExceptionHandler(TemplatePlaceholderException.class)
    public ResponseEntity<Map<String, Object>> handlePlaceholder(TemplatePlaceholderException e) {
        return ResponseEntity.status(422).body(base("VALIDATION_FAILED", e.getMessage()));
    }

    @ExceptionHandler({HttpMessageNotReadableException.class,
                       MethodArgumentTypeMismatchException.class,
                       MissingServletRequestParameterException.class})
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception e) {
        return ResponseEntity.status(422).body(base("VALIDATION_FAILED", "请求参数格式不正确"));
    }

    @ExceptionHandler(org.springframework.web.multipart.MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleUploadTooLarge(
            org.springframework.web.multipart.MaxUploadSizeExceededException e) {
        // Spring 在 multipart 解析阶段就拒收超限请求，此时请求还没进 Controller，
        // AssetController 里的 5MB 判断根本轮不到执行。若不单独处理，
        // 会落到下面的 Exception 兜底变成 500「服务端异常」——用户传张手机原图
        // 就被告知"请联系管理员"，且误以为系统坏了。
        // 这里按输入不合法返回 422，并说明具体上限与处置办法。
        return ResponseEntity.status(422).body(base("VALIDATION_FAILED",
                "图片超过 5MB 上限，请压缩后重试（手机原图通常 3–10MB，可用系统截图或降低分辨率）"));
    }

    @ExceptionHandler(org.springframework.web.servlet.resource.NoResourceFoundException.class)
    public ResponseEntity<Map<String, Object>> handleNotFound(Exception e) {
        return ResponseEntity.status(404).body(base("NOT_FOUND", "资源不存在"));
    }

    @ExceptionHandler(org.springframework.dao.DataIntegrityViolationException.class)
    public ResponseEntity<Map<String, Object>> handleDataIntegrity(
            org.springframework.dao.DataIntegrityViolationException e) {
        // 兜底（评审 P2-2）：字段级校验是主防线，但唯一约束/列宽/非空约束这类
        // 数据库侧拒绝不应该以 500"服务端异常"的形式抛给用户——那是把编程错误当运维故障。
        // 记 error 日志（含 traceId）便于定位，对外统一 422 并说明是数据不合法。
        log.error("数据完整性约束被触发 traceId={}", MDC.get("traceId"), e);
        String msg = "提交的数据不合法（违反唯一约束或字段长度/取值限制），请检查后重试";
        String detail = e.getMostSpecificCause() == null ? null : e.getMostSpecificCause().getMessage();
        if (detail != null && (detail.contains("too long") || detail.contains("value too long"))) {
            msg = "提交的数据超出字段长度限制，请缩短后重试";
        } else if (detail != null && detail.contains("duplicate key")) {
            msg = "数据已存在（唯一约束冲突），请不要重复提交";
        }
        return ResponseEntity.status(422).body(base("VALIDATION_FAILED", msg));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleOther(Exception e) {
        log.error("未处理异常 traceId={}", MDC.get("traceId"), e);
        return ResponseEntity.status(500).body(base("INTERNAL", "服务端异常，请联系管理员"));
    }

    private static Map<String, Object> base(String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        String traceId = MDC.get("traceId");
        if (traceId != null) body.put("traceId", traceId);
        return body;
    }

    /** 供业务层构造 422 多错误列表 */
    public static ApiException validation(List<String> errors) {
        return new ApiException(422, "VALIDATION_FAILED",
                errors.isEmpty() ? "参数校验失败" : errors.get(0), new ArrayList<>(errors));
    }
}