package com.mailops.demo.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话认证过滤器（架构方案 5.3 实现要点 1）。
 *
 * 每次请求：
 * 1. 从 Cookie（或 Authorization: Bearer，便于接口测试）取会话
 * 2. 会话有效则塞入 SecurityContext，并滑动续期（30 分钟无操作失效）
 * 3. 会话无效则不设认证 → 受保护路径由 Spring Security 返回 401
 *
 * 不做鉴权判断本身：哪些路径要登录、要什么权限，统一在 SecurityConfig 里声明。
 */
public class SessionAuthFilter extends OncePerRequestFilter {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final LocalPasswordAuthProvider authProvider;

    public SessionAuthFilter(LocalPasswordAuthProvider authProvider) {
        this.authProvider = authProvider;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        try {
            String sessionId = authProvider.readSessionCookie(request);
            if (sessionId != null) {
                AuthenticatedUser user = authProvider.resolveCurrentUser(request);
                if (user != null) {
                    List<GrantedAuthority> authorities = new ArrayList<>();
                    authorities.add(new SimpleGrantedAuthority("ROLE_" + user.role().code().toUpperCase()));
                    for (String p : user.role().permissions()) {
                        authorities.add(new SimpleGrantedAuthority(p));
                    }
                    var auth = new UsernamePasswordAuthenticationToken(user, null, authorities);
                    SecurityContextHolder.getContext().setAuthentication(auth);
                    request.setAttribute(SessionAuthFilter.class.getName() + ".USER", user);
                    // 滑动续期
                    authProvider.touch(sessionId);
                }
            }
            chain.doFilter(request, response);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /** 统一的 JSON 错误响应体（架构方案 9：code / message / traceId） */
    static void writeError(HttpServletResponse resp, int status, String code, String message) throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("code", code);
        body.put("message", message);
        Object trace = currentTraceId();
        if (trace != null) body.put("traceId", trace);
        JSON.writeValue(resp.getWriter(), body);
    }

    /** 从当前请求上下文取 traceId（由 TraceIdFilter 注入），没有就返回 null */
    private static Object currentTraceId() {
        var ctx = org.slf4j.MDC.get("traceId");
        return ctx;
    }
}
