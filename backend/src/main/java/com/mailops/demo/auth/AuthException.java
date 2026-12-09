package com.mailops.demo.auth;

/** 认证失败。带 httpStatus 供 Controller 决定 401 还是 429。 */
public class AuthException extends RuntimeException {

    private final int httpStatus;
    private final String code;

    public AuthException(String message) {
        this(message, 401, "UNAUTHORIZED");
    }

    public AuthException(String message, int httpStatus, String code) {
        super(message);
        this.httpStatus = httpStatus;
        this.code = code;
    }

    public int httpStatus() { return httpStatus; }

    public String code() { return code; }
}