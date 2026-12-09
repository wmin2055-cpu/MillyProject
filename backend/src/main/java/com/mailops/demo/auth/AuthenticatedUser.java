package com.mailops.demo.auth;

import java.util.List;

/**
 * 已认证用户。login / me 接口的响应体直接由它序列化（架构方案 9.1）。
 * 注意：不含 password_hash，也不含任何凭据。
 */
public record AuthenticatedUser(
    long userId,
    String username,
    String displayName,
    Role role,
    long expiresInSeconds
) {
    public List<String> permissions() {
        return role.permissions();
    }

    /** 前端渲染用：role 字段是 code，roleLabel 是中文名 */
    public String roleCode() {
        return role.code();
    }

    public String roleLabel() {
        return role.label();
    }
}