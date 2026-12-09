package com.mailops.demo.auth;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 方法级权限声明。value 为权限串（见 {@link Role}），满足其中任意一个即放行。
 * 未登录 → 401（由 SecurityConfig 处理）；已登录但无权限 → 403。
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequirePermission {
    String[] value();
}