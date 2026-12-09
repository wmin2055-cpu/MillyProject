package com.mailops.demo.auth;

import com.mailops.demo.api.GlobalExceptionHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 注册业务拦截器：traceId + 权限校验。
 * （SecurityConfig 里的 TraceIdFilter 已覆盖所有请求；这里再注册一次是双保险，
 *   因为 Security 过滤器链对静态资源路径会先短路——见 SecurityConfig 注释。）
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final PermissionInterceptor permissionInterceptor;

    public WebConfig(PermissionInterceptor permissionInterceptor) {
        this.permissionInterceptor = permissionInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(permissionInterceptor)
                .addPathPatterns("/api/**")
                .excludePathPatterns("/api/health", "/api/auth/login", "/api/unsubscribe/**", "/api/callback/**");
    }
}