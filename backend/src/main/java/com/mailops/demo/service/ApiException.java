package com.mailops.demo.service;

import java.util.List;

/** 业务异常：自带 HTTP 状态与错误码，由 GlobalExceptionHandler 统一转 JSON。 */
public class ApiException extends RuntimeException {

    private final int status;
    private final String code;
    private final List<String> errors;

    public ApiException(int status, String code, String message) {
        this(status, code, message, null);
    }

    public ApiException(int status, String code, String message, List<String> errors) {
        super(message);
        this.status = status;
        this.code = code;
        this.errors = errors;
    }

    public static ApiException notFound(String message) {
        return new ApiException(404, "NOT_FOUND", message);
    }

    public static ApiException conflict(String message) {
        return new ApiException(409, "STATE_CONFLICT", message);
    }

    public static ApiException invalid(List<String> errors) {
        return new ApiException(422, "VALIDATION_FAILED",
                errors.isEmpty() ? "参数校验失败" : errors.get(0), errors);
    }

    public static ApiException rateLimited(String message) {
        return new ApiException(429, "RATE_LIMITED", message);
    }

    public int status() { return status; }

    public String code() { return code; }

    public List<String> errors() { return errors; }
}