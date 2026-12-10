package com.mailops.demo.service;

import com.mailops.demo.mail.Placeholders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;

/**
 * 逐用户占位符替换 + 退订令牌签名（架构方案 3.3 / 5.4）。
 *
 * 占位符白名单固定，实发报文不允许残留 ${：
 *   ${unsubscribeUrl} → HMAC 签名链接（不允许缺失）
 *   ${nickname}       → HTML 转义后的昵称
 *   ${email}          → 收件邮箱（调试用，不进正文展示时也替换掉，避免残留）
 *
 * 退订令牌 = HMAC-SHA256(userId:batchId, secret)，Base64URL。
 * 篡改参数验签失败 → 退订页返回"链接无效"，且不修改任何用户状态（M4-AC5）。
 *
 * 密钥口径（评审 B-2，**无默认值**）：
 * - 必须由 `mail.unsubscribe.secret` / 环境变量 MAIL_UNSUBSCRIBE_SECRET 显式提供；
 *   未配置时**启动直接失败**，不再回落到仓库里的硬编码字符串（那等于任何人都能离线伪造退订链接）。
 * - 历史默认值 {@code dev-only-change-me-in-production} 已进入 git 历史，视为已泄露，
 *   显式配置该值同样拒绝启动。
 * - 长度至少 16 字符，避免弱密钥。
 */
@Service
public class Personalizer {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(Personalizer.class);

    /** 曾入库的默认密钥：已公开，禁止继续使用（fail-closed） */
    static final String LEGACY_DEFAULT_SECRET = "dev-only-change-me-in-production";

    private static final int MIN_SECRET_LENGTH = 16;

    private final String secret;
    private final String baseUrl;

    public Personalizer(@Value("${mail.unsubscribe.secret:}") String secret,
                        @Value("${mail.unsubscribe.base-url:http://127.0.0.1:8080}") String baseUrl) {
        this.secret = requireSecret(secret);
        this.baseUrl = baseUrl == null || baseUrl.isBlank()
                ? "http://127.0.0.1:8080" : (baseUrl.endsWith("/")
                    ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl);
        log.info("退订令牌签名密钥已配置（来源 mail.unsubscribe.secret / MAIL_UNSUBSCRIBE_SECRET）");
    }

    /**
     * 校验并返回密钥；不合格即抛异常（Spring 启动失败，不会带着弱密钥跑起来）。
     *
     * @throws IllegalStateException 密钥缺失、等于历史默认值、或过短
     */
    public static String requireSecret(String raw) {
        String v = raw == null ? "" : raw.trim();
        if (v.isEmpty()) {
            throw new IllegalStateException(
                "mail.unsubscribe.secret 未配置：退订链接签名密钥必须显式提供，"
                + "未配置时拒绝启动（评审 B-2，无默认值）。"
                + "请设置环境变量 MAIL_UNSUBSCRIBE_SECRET=<至少 16 位随机串>，"
                + "或在 application.properties 覆盖 mail.unsubscribe.secret");
        }
        if (LEGACY_DEFAULT_SECRET.equals(v)) {
            throw new IllegalStateException(
                "mail.unsubscribe.secret 使用了已入库并公开的历史默认值，任何人都能离线伪造退订链接，"
                + "拒绝启动（评审 B-2）。请替换为随机密钥："
                + "openssl rand -base64 32 → MAIL_UNSUBSCRIBE_SECRET");
        }
        if (v.length() < MIN_SECRET_LENGTH) {
            throw new IllegalStateException(
                "mail.unsubscribe.secret 长度不足 " + MIN_SECRET_LENGTH + " 个字符，存在被爆破风险，拒绝启动（评审 B-2）");
        }
        return v;
    }

    /** 退订令牌：userId:batchId 的 HMAC，Base64URL 无填充 */
    public String unsubscribeToken(long userId, long batchId) {
        String payload = userId + ":" + batchId;
        return hmac(payload).replace("=", "").replace("+", "-").replace("/", "_");
    }

    /** 验签：退订页 URL 同时带 u/b 参数，token 证明这两个参数由我方签发（M4-AC5） */
    public boolean verifyToken(String token, long userId, long batchId) {
        if (token == null || token.isBlank()) return false;
        String expected = unsubscribeToken(userId, batchId);
        // 常量时间比较，避免时序侧信道
        if (expected.length() != token.length()) return false;
        int diff = 0;
        for (int i = 0; i < expected.length(); i++) {
            diff |= expected.charAt(i) ^ token.charAt(i);
        }
        return diff == 0;
    }

    /** 退订链接：带 userId + batchId + token，前端展示与邮件正文共用 */
    public String unsubscribeUrl(long userId, long batchId) {
        return baseUrl + "/api/unsubscribe?u=" + userId + "&b=" + batchId
                + "&token=" + unsubscribeToken(userId, batchId);
    }

    /**
     * 逐封渲染：把占位符替换成该收件人的最终值。
     *
     * 评审 S-8：改用**一次正则扫描**替换，而不是链式 String.replace。
     * 链式替换的问题：先把 ${nickname} 换成用户昵称，若昵称里恰好含 "${email}" 字样，
     * 下一轮 replace 会把用户数据当模板再替换一次（用户可控内容被当代码执行）。
     * 单次扫描只匹配**原始模板**里的占位符，替换进去的值不再参与匹配。
     *
     * @return 可直接投递的 HTML；若替换后仍有残留 ${，抛异常（不投递）
     */
    public String render(String html, long userId, long batchId, String nickname, String email) {
        if (html == null) throw new com.mailops.demo.mail.TemplatePlaceholderException("邮件正文为空");

        Map<String, String> values = new java.util.LinkedHashMap<>();
        values.put("unsubscribeUrl", unsubscribeUrl(userId, batchId));
        values.put("nickname", escapeHtml(nickname == null ? "" : nickname));
        values.put("email", escapeHtml(email == null ? "" : email));
        values.put("batchNo", escapeHtml(batchNo(batchId)));

        java.util.regex.Matcher m = PLACEHOLDER.matcher(html);
        StringBuilder out = new StringBuilder(html.length());
        while (m.find()) {
            String name = m.group(1);
            String v = values.get(name);
            // 未知占位符保留原样，由 Placeholders.assertNoResidual 统一拦截（保持既有失败口径）
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(v == null ? m.group(0) : v));
        }
        m.appendTail(out);
        String rendered = out.toString();

        Placeholders.assertNoResidual(rendered, email);
        Placeholders.assertUnsubscribePresent(rendered);
        return rendered;
    }

    /** 模板占位符：${name}，name 只允许字母数字下划线——避免把用户数据里的花括号当占位符 */
    private static final java.util.regex.Pattern PLACEHOLDER =
            java.util.regex.Pattern.compile("\\$\\{([A-Za-z0-9_]+)\\}");

    /** HTML 转义（邮件正文里的用户昵称必须转义，防邮件客户端渲染注入） */
    public static String escapeHtml(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(raw.length() + 16);
        for (char c : raw.toCharArray()) {
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private String hmac(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("退订令牌签名失败", e);
        }
    }

    private static String batchNo(long batchId) {
        return String.valueOf(batchId);
    }

    /** 供 Controller 组装退订页时读 baseUrl */
    public String baseUrl() {
        return baseUrl;
    }

    /** 供 /api/health 核对密钥是否已生效（不暴露密钥本身） */
    public boolean secretConfigured() {
        return secret != null && !secret.isBlank();
    }

    public record TokenPayload(long userId, long batchId) {}

    /** 供健康检查展示：不返回密钥，只说"已配置/长度"。 */
    public Map<String, Object> describe() {
        return Map.of("secretConfigured", secretConfigured(), "secretLength", secret.length());
    }
}