package com.mailops.demo.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 越权校验拦截器（架构方案 5.3 实现要点 2/4）。
 *
 * 用法：在 Controller 方法上标注 {@code @RequirePermission("campaign:send")}，
 * 本拦截器统一校验并返回 403，避免每个 Controller 各写一遍。
 *
 * 同时提供 {@link #currentUser()}，让业务层取操作人（M1-AC5：操作人不从前端传）。
 */
@Component
public class PermissionInterceptor implements HandlerInterceptor {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        if (!(handler instanceof org.springframework.web.method.HandlerMethod hm)) {
            return true;
        }
        RequirePermission required = hm.getMethodAnnotation(RequirePermission.class);
        if (required == null) {
            required = hm.getBeanType().getAnnotation(RequirePermission.class);
        }
        if (required == null) return true;

        AuthenticatedUser user = currentUser();
        if (user == null) {
            write(response, 401, "UNAUTHORIZED", "未登录或会话已失效");
            return false;
        }
        for (String p : required.value()) {
            if (user.role().has(p)) return true;
        }
        write(response, 403, "FORBIDDEN", "无权执行此操作");
        return false;
    }

    /** 当前登录用户；未登录返回 null */
    public static AuthenticatedUser currentUser() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AuthenticatedUser u) {
            return u;
        }
        return null;
    }

    /** 当前登录用户，未登录抛 AuthException（业务层需要操作人时用） */
    public static AuthenticatedUser requireUser() {
        AuthenticatedUser u = currentUser();
        if (u == null) throw new AuthException("未登录或会话已失效");
        return u;
    }

    private static void write(HttpServletResponse resp, int status, String code, String message)
            throws java.io.IOException {
        resp.setStatus(status);
        resp.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        String traceId = org.slf4j.MDC.get("traceId");
        if (traceId != null) body.put("traceId", traceId);
        JSON.writeValue(resp.getWriter(), body);
    }
}