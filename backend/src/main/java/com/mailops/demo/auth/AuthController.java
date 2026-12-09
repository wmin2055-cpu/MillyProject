package com.mailops.demo.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 登录 / 登出 / 当前用户（架构方案 9.1）。
 *
 * 登录响应同时 Set-Cookie MOPSESSION（HttpOnly; SameSite=Lax; Path=/; Secure 视部署而定），
 * 并返回 permissions 列表——前端按权限渲染按钮，不能"点了再报错"（M1-AC4）。
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {

    private final LocalPasswordAuthProvider authProvider;

    public AuthController(LocalPasswordAuthProvider authProvider) {
        this.authProvider = authProvider;
    }

    @PostMapping("/login")
    public Map<String, Object> login(@RequestBody(required = false) Map<String, Object> body,
                                     HttpServletRequest request, HttpServletResponse response) {
        String username = body == null ? null : str(body.get("username"));
        String password = body == null ? null : str(body.get("password"));

        AuthProvider.AuthResult result = authProvider.authenticate(username, password, request);
        response.addCookie(authProvider.buildCookie(result.sessionId(), isSecure(request)));

        Map<String, Object> r = userBody(result.user());
        r.put("csrfToken", result.csrfToken());
        return r;
    }

    @PostMapping("/logout")
    public Map<String, Object> logout(HttpServletRequest request, HttpServletResponse response) {
        authProvider.invalidate(request);
        response.addCookie(authProvider.clearCookie(isSecure(request)));
        return Map.of("ok", true);
    }

    /** 前端刷新页面时恢复权限；未登录由 SecurityConfig 返回 401 */
    @GetMapping("/me")
    public Map<String, Object> me() {
        return userBody(PermissionInterceptor.requireUser());
    }

    private Map<String, Object> userBody(AuthenticatedUser u) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("userId", u.userId());
        r.put("username", u.username());
        r.put("displayName", u.displayName());
        r.put("role", u.role().code());
        r.put("roleLabel", u.role().label());
        r.put("permissions", u.permissions());
        r.put("expiresIn", u.expiresInSeconds());
        return r;
    }

    /** 异常统一交给全局异常处理器，AuthException → 401/423 */
    private static boolean isSecure(HttpServletRequest req) {
        return req.isSecure() || "https".equalsIgnoreCase(req.getHeader("X-Forwarded-Proto"));
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }
}