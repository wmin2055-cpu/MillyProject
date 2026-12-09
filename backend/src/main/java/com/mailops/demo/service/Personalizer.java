package com.mailops.demo.service;

import com.mailops.demo.mail.Placeholders;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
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
 */
@Service
public class Personalizer {

    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(Personalizer.class);

    private final String secret;
    private final String baseUrl;

    public Personalizer(@Value("${mail.unsubscribe.secret:dev-only-change-me-in-production}") String secret,
                        @Value("${mail.unsubscribe.base-url:http://127.0.0.1:8080}") String baseUrl) {
        this.secret = secret == null || secret.isBlank() ? "dev-only-change-me-in-production" : secret;
        this.baseUrl = baseUrl == null || baseUrl.isBlank()
                ? "http://127.0.0.1:8080" : (baseUrl.endsWith("/")
                    ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl);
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
     * @return 可直接投递的 HTML；若替换后仍有残留 ${，抛异常（不投递）
     */
    public String render(String html, long userId, long batchId, String nickname, String email) {
        if (html == null) throw new com.mailops.demo.mail.TemplatePlaceholderException("邮件正文为空");
        String out = html
                .replace("${unsubscribeUrl}", unsubscribeUrl(userId, batchId))
                .replace("${nickname}", escapeHtml(nickname == null ? "" : nickname))
                .replace("${email}", escapeHtml(email == null ? "" : email))
                .replace("${batchNo}", escapeHtml(batchNo(batchId)));

        Placeholders.assertNoResidual(out, email);
        Placeholders.assertUnsubscribePresent(out);
        return out;
    }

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

    public record TokenPayload(long userId, long batchId) {}
}