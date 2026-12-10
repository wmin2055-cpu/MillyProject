package com.mailops.demo.auth;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.util.matcher.AntPathRequestMatcher;

/**
 * 鉴权声明（架构方案 5.3 实现要点 1/2）。
 *
 * 匿名可达：健康检查、登录、退订页、服务商回调、前端静态资源。
 * 其余 /api/** 一律先登录（未登录 401），越权按角色判定（403）。
 *
 * 注意两点实现取舍，已写进 docs/design/后端实现说明.md：
 * 1. SessionCreationPolicy.STATELESS —— 会话由我们自己的 ops_session 表管理，
 *    不让 Servlet 容器再抢一份 JSESSIONID。
 * 2. CSRF 关闭 —— 会话 Cookie 是 HttpOnly + SameSite=Lax，且接口只接受 application/json；
 *    若将来把本模块挂到跨域网关，必须改回 csrf().csrfTokenRepository(...)。
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    private final LocalPasswordAuthProvider authProvider;

    public SecurityConfig(LocalPasswordAuthProvider authProvider) {
        this.authProvider = authProvider;
    }

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .csrf(csrf -> csrf.disable())
            .cors(cors -> cors.disable())
            .httpBasic(basic -> basic.disable())
            .formLogin(form -> form.disable())
            .logout(logout -> logout.disable())
            .sessionManagement(sm -> sm.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                // ---- 匿名可达 ----
                .requestMatchers(HttpMethod.GET, "/api/health").permitAll()
                .requestMatchers(HttpMethod.POST, "/api/auth/login").permitAll()
                .requestMatchers("/api/unsubscribe/**").permitAll()
                .requestMatchers("/api/callback/**").permitAll()
                // 邮件素材（图片）读取必须匿名：收件人的邮件客户端没有登录态，
                // 若要求登录，收件人看到的全是裂图。URL 含 32 位随机串，不可枚举。
                // 上传（POST /api/assets）仍走 @RequirePermission("template:write")。
                .requestMatchers(HttpMethod.GET, "/api/assets/**").permitAll()
                // 前端页面与静态资源（登录页本身必须匿名可达）
                .requestMatchers("/", "/index.html", "/app.js", "/app.css", "/favicon.ico",
                                 "/assets/**", "/error").permitAll()
                // 其余接口（含 /api/** 与 /mailops/**）需要登录
                .requestMatchers("/api/**").authenticated()
                .anyRequest().permitAll()
            )
            // 未登录 → 401 JSON；已登录无权限 → 403 JSON（语义要分清）
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint((req, resp, e) ->
                    SessionAuthFilter.writeError(resp, 401, "UNAUTHORIZED", "未登录或会话已失效"))
                .accessDeniedHandler((req, resp, e) ->
                    SessionAuthFilter.writeError(resp, 403, "FORBIDDEN", "无权执行此操作"))
            )
            // 方法级角色判定（越权返回 403，不是 401）
            .addFilterBefore(new TraceIdFilter(), UsernamePasswordAuthenticationFilter.class)
            .addFilterBefore(new SessionAuthFilter(authProvider), UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}