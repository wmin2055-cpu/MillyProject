package com.mailops.demo.auth;

import java.util.List;
import java.util.Locale;

/** 三角色 + 权限映射（架构方案 5.3）。认证方式无关，授权只认角色。 */
public enum Role {

    ADMIN("admin", "管理员", List.of(
        "template:write", "template:read",
        "campaign:read", "campaign:send", "campaign:delete",
        "segment:read", "segment:manage",
        "batch:retry", "batch:delete",
        "audit:read"
    )),

    OPERATOR("operator", "运营", List.of(
        "template:write", "template:read",
        "campaign:read", "campaign:send",
        "segment:read",
        "batch:retry",
        "audit:read"
    )),

    VIEWER("viewer", "只读", List.of(
        "template:read",
        "campaign:read",
        "segment:read"
    ));

    private final String code;
    private final String label;
    private final List<String> permissions;

    Role(String code, String label, List<String> permissions) {
        this.code = code;
        this.label = label;
        this.permissions = permissions;
    }

    public String code() { return code; }

    public String label() { return label; }

    public List<String> permissions() { return permissions; }

    public boolean has(String permission) {
        return permissions.contains(permission);
    }

    public static Role of(String code) {
        if (code == null) return VIEWER;
        String c = code.trim().toLowerCase(Locale.ROOT);
        for (Role r : values()) {
            if (r.code.equals(c)) return r;
        }
        return VIEWER;
    }
}
