package com.mailops.demo.mail;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 阿里云 DirectMail HTTP API 通道（SingleSendMail，单封投递）。
 *
 * 签名算法：阿里云 RPC 风格 signature v1（HMAC-SHA1）。
 * 只依赖 JDK HttpClient 与 Jackson，不引入 SDK（3.5G 机器上 SDK 依赖树偏重）。
 *
 * 凭据只从配置文件/环境变量读，绝不写进代码：
 *   mail.directmail.access-key-id / mail.directmail.access-key-secret
 *   或环境变量 MAIL_DIRECTMAIL_ACCESS_KEY_ID / MAIL_DIRECTMAIL_ACCESS_KEY_SECRET
 */
@Component
public class DirectMailSender implements MailSender {

    private static final Logger log = LoggerFactory.getLogger(DirectMailSender.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final String endpoint;
    private final String accessKeyId;
    private final String accessKeySecret;
    private final String region;
    private final String defaultFrom;
    private final String defaultFromName;
    private final HttpClient http;

    public DirectMailSender(
            @Value("${mail.directmail.endpoint:https://dm.aliyuncs.com}") String endpoint,
            @Value("${mail.directmail.access-key-id:}") String accessKeyId,
            @Value("${mail.directmail.access-key-secret:}") String accessKeySecret,
            @Value("${mail.directmail.region:cn-hangzhou}") String region,
            @Value("${mail.from:no-reply@example.com}") String defaultFrom,
            @Value("${mail.from-name:Milly Studio}") String defaultFromName) {
        this.endpoint = endpoint == null ? "" : endpoint.trim();
        this.accessKeyId = accessKeyId == null ? "" : accessKeyId.trim();
        this.accessKeySecret = accessKeySecret == null ? "" : accessKeySecret.trim();
        this.region = region == null ? "cn-hangzhou" : region.trim();
        this.defaultFrom = defaultFrom;
        this.defaultFromName = defaultFromName;
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    @Override
    public String provider() {
        return "directmail";
    }

    @Override
    public boolean isConfigured() {
        return configError() == null;
    }

    @Override
    public String configError() {
        if (accessKeyId.isEmpty()) return "mail.directmail.access-key-id 未配置";
        if (accessKeySecret.isEmpty()) return "mail.directmail.access-key-secret 未配置";
        if (endpoint.isEmpty()) return "mail.directmail.endpoint 未配置";
        if (!endpoint.startsWith("http")) return "mail.directmail.endpoint 必须是 http(s) 地址";
        return null;
    }

    @Override
    public SendResult send(SendRequest req) {
        Placeholders.assertNoResidual(req.html(), req.to());
        Placeholders.assertUnsubscribePresent(req.html());
        String err = configError();
        if (err != null) return SendResult.retryable("DM_NOT_CONFIGURED", err);

        Map<String, String> params = new TreeMap<>();
        params.put("Action", "SingleSendMail");
        params.put("AccountName", req.from() == null || req.from().isBlank() ? defaultFrom : req.from());
        params.put("AddressType", "1");                       // 1 = 发信地址
        params.put("ReplyToAddress", "false");
        params.put("ToAddress", req.to());
        params.put("Subject", req.subject());
        params.put("HtmlBody", req.html());
        params.put("Format", "JSON");
        params.put("Version", "2015-11-23");
        params.put("AccessKeyId", accessKeyId);
        params.put("SignatureMethod", "HMAC-SHA1");
        params.put("SignatureVersion", "1.0");
        params.put("SignatureNonce", UUID.randomUUID().toString());
        params.put("Timestamp", TS.format(ZonedDateTime.now(ZoneOffset.UTC)));
        params.put("RegionId", region);
        if (req.fromName() != null && !req.fromName().isBlank()) {
            // DirectMail 用 FromAlias 展示发件人名称
            params.put("FromAlias", req.fromName());
        }
        if (req.headers() != null && req.headers().get("X-Notify-Message-ID") != null) {
            // 便于服务商侧去重（架构方案 4.5 投递层）
            params.put("X-Notify-Message-ID", req.headers().get("X-Notify-Message-ID"));
        }
        params.put("Signature", sign(params, accessKeySecret));

        try {
            String body = formEncode(params);
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    .header("Accept", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = http.send(request, HttpResponse.BodyHandlers.ofString());
            return parse(resp.statusCode(), resp.body());
        } catch (IOException e) {
            return SendResult.retryable("DM_IO", "DirectMail 网络异常: "
                    + e.getClass().getSimpleName() + " " + truncate(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return SendResult.retryable("DM_INTERRUPTED", "DirectMail 调用被中断");
        } catch (RuntimeException e) {
            return SendResult.retryable("DM_RUNTIME", "DirectMail 调用异常: " + truncate(e.getMessage()));
        }
    }

    /** 解析 DirectMail 响应：HTTP 200 + Code=OK 为成功；其余按 Code 分类重试。 */
    SendResult parse(int status, String body) {
        if (status == 429) {
            return SendResult.retryable("DM_RATE_LIMITED", "DirectMail 限流(429)");
        }
        if (status >= 500) {
            return SendResult.retryable("DM_SERVER_ERROR", "DirectMail 服务端错误 HTTP " + status);
        }
        JsonNode root;
        try {
            root = JSON.readTree(body == null ? "{}" : body);
        } catch (Exception e) {
            if (status == 200) {
                // 200 但响应不是 JSON，无法确认结果 → 视为可重试
                return SendResult.retryable("DM_BAD_PAYLOAD", "DirectMail 响应无法解析");
            }
            return SendResult.fatal("DM_HTTP_" + status, "DirectMail 响应无法解析（HTTP " + status + "）");
        }
        String code = text(root, "Code");
        String message = text(root, "Message");
        if ("OK".equals(code) || (code == null && status == 200)) {
            String msgId = text(root, "RequestId");
            return SendResult.ok(msgId == null ? "dm-" + UUID.randomUUID() : msgId);
        }
        // 不可重试：地址非法、内容违规、发信地址未验证
        Set<String> fatalCodes = Set.of(
                "InvalidToAddress", "InvalidAddress", "InvalidMailAddress",
                "ForbiddenContainUnsubscribe", "InvalidHtmlBody", "MailContentDenied",
                "InvalidAccountName", "AccountNameInvalid", "NotVerified"
        );
        if (code != null && fatalCodes.contains(code)) {
            return SendResult.fatal("DM_" + code, message == null ? code : message);
        }
        // 其余（Throttling.User、ServiceUnavailable、InternalError 等）按可重试
        return SendResult.retryable("DM_" + (code == null ? "UNKNOWN" : code),
                message == null ? "DirectMail 返回失败" : message);
    }

    /** 阿里云 RPC 签名：先规范化参数，再 PercentEncode 拼 CanonicalizedQueryString，最后 HMAC-SHA1。 */
    static String sign(Map<String, String> params, String secret) {
        String canonical = canonicalQuery(params);
        String toSign = "POST" + "&" + percentEncode("/") + "&" + percentEncode(canonical);
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec((secret + "&").getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            byte[] out = mac.doFinal(toSign.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            throw new IllegalStateException("DirectMail 签名失败", e);
        }
    }

    static String canonicalQuery(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (e.getValue() == null || e.getValue().isEmpty()) continue;
            if (sb.length() > 0) sb.append('&');
            sb.append(percentEncode(e.getKey())).append('=').append(percentEncode(e.getValue()));
        }
        return sb.toString();
    }

    static String formEncode(Map<String, String> params) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (e.getValue() == null) continue;
            if (sb.length() > 0) sb.append('&');
            sb.append(percentEncode(e.getKey())).append('=').append(percentEncode(e.getValue()));
        }
        return sb.toString();
    }

    /**
     * 阿里云要求的 percent encode：空格转 %20，* 转 %2A，~ 不转，其余按 RFC3986。
     * URLEncoder 会把空格编成 '+' 且把 ~ 编成 %7E，两者都与阿里云规则不符，所以自己实现。
     */
    static String percentEncode(String value) {
        if (value == null) return "";
        try {
            String enc = URLEncoder.encode(value, StandardCharsets.UTF_8);
            return enc.replace("+", "%20")
                      .replace("*", "%2A")
                      .replace("%7E", "~");
        } catch (Exception e) {
            return value;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v == null || v.isNull() ? null : v.asText();
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() <= 200 ? s : s.substring(0, 200) + "...";
    }
}
