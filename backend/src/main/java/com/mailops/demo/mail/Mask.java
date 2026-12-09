package com.mailops.demo.mail;

/**
 * 邮箱脱敏。序列化层统一调用，页面/接口响应里不出现完整邮箱（S3-AC3）。
 *
 * a@example.com        -> a***@example.com
 * ab@example.com       -> a***@example.com
 * longname@example.com -> l***@example.com
 */
public final class Mask {

    private Mask() {}

    public static String email(String raw) {
        if (raw == null || raw.isBlank()) return "";
        int at = raw.lastIndexOf('@');
        if (at <= 0) return "***";
        String local = raw.substring(0, at);
        String domain = raw.substring(at);
        if (local.length() == 1) return local + "***" + domain;
        return local.charAt(0) + "***" + domain;
    }

    /** 日志用：与 email 同策略，避免日志泄露完整地址（S3-AC3） */
    public static String forLog(String raw) {
        return email(raw);
    }
}