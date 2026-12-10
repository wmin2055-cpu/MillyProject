package com.mailops.demo.mail;

import jakarta.mail.*;
import jakarta.mail.internet.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.UnsupportedEncodingException;
import java.util.Date;
import java.util.Properties;

/**
 * 标准 SMTP 通道（架构方案 1.3：465/SSL 或 587/STARTTLS）。
 *
 * 只做单封投递，不做重试、不限速。错误分类见 {@link #classify}：
 * - 4xx / 连接超时 / 网络异常 → 可重试
 * - 5xx 收件人拒收 / 地址非法  → 不可重试
 */
@Component
public class SmtpSender implements MailSender {

    private static final Logger log = LoggerFactory.getLogger(SmtpSender.class);

    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final boolean ssl;
    private final boolean starttls;
    private final int connectionTimeout;
    private final int readTimeout;

    public SmtpSender(
            @Value("${mail.smtp.host:}") String host,
            @Value("${mail.smtp.port:465}") int port,
            @Value("${mail.smtp.username:}") String username,
            @Value("${mail.smtp.password:}") String password,
            @Value("${mail.smtp.ssl:true}") boolean ssl,
            @Value("${mail.smtp.starttls:false}") boolean starttls,
            @Value("${mail.smtp.connection-timeout:5000}") int connectionTimeout,
            @Value("${mail.smtp.timeout:10000}") int readTimeout) {
        this.host = host == null ? "" : host.trim();
        this.port = port;
        this.username = username == null ? "" : username.trim();
        this.password = password == null ? "" : password;
        this.ssl = ssl;
        this.starttls = starttls;
        this.connectionTimeout = connectionTimeout;
        this.readTimeout = readTimeout;
    }

    @Override
    public String provider() {
        return "smtp";
    }

    @Override
    public boolean isConfigured() {
        return configError() == null;
    }

    @Override
    public String configError() {
        if (host.isEmpty()) return "mail.smtp.host 未配置";
        if (username.isEmpty()) return "mail.smtp.username 未配置";
        if (password.isEmpty()) return "mail.smtp.password 未配置";
        if (port <= 0 || port > 65535) return "mail.smtp.port 非法: " + port;
        return null;
    }

    @Override
    public SendResult send(SendRequest req) {
        Placeholders.assertNoResidual(req.html(), req.to());
        Placeholders.assertUnsubscribePresent(req.html());
        String err = configError();
        if (err != null) return SendResult.retryable("SMTP_NOT_CONFIGURED", err);

        try {
            Session session = Session.getInstance(buildProps(), new Authenticator() {
                @Override
                protected PasswordAuthentication getPasswordAuthentication() {
                    return new PasswordAuthentication(username, password);
                }
            });
            MimeMessage msg = new MimeMessage(session);
            Address from = new InternetAddress(req.from(), req.fromName(), "UTF-8");
            msg.setFrom(from);
            msg.setRecipient(Message.RecipientType.TO, new InternetAddress(req.to()));
            msg.setSubject(req.subject(), "UTF-8");
            msg.setSentDate(new Date());
            msg.setContent(req.html(), "text/html; charset=UTF-8");
            if (req.headers() != null) {
                for (var e : req.headers().entrySet()) {
                    msg.setHeader(e.getKey(), e.getValue());
                }
            }
            String msgId = msg.getMessageID();
            Transport.send(msg);
            return SendResult.ok(msgId == null ? "smtp-" + req.idempotencyKey() : msgId);
        } catch (UnsupportedEncodingException e) {
            return SendResult.fatal("SMTP_ENCODING", "发件人名称编码失败: " + e.getMessage());
        } catch (MessagingException e) {
            return classify(e);
        } catch (RuntimeException e) {
            return SendResult.retryable("SMTP_IO", "SMTP 调用异常: " + e.getClass().getSimpleName()
                    + " " + e.getMessage());
        }
    }

    /** SMTP 错误分类：4xx 与网络类可重试，5xx 不可重试。 */
    SendResult classify(MessagingException e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();

        // 评审 P2-3（QA）：地址格式非法必须**直接 failed**，不能进退避重试。
        // 实测 `abc@` 这类地址（缺域名）走 jakarta.mail 时抛出的是
        // MessagingException("Missing domain")/AddressException，不是 SendFailedException，
        // 旧实现一律落到兜底的 SMTP_ERROR（可重试）→ 白白占用配额并排 1/5/15 分钟重试。
        if (isAddressSyntaxError(e) || isAddressSyntaxError(root)) {
            return SendResult.fatal("INVALID_ADDRESS",
                    "收件地址格式非法（不可重试）: " + truncate(root.getMessage()));
        }

        if (root instanceof SendFailedException sfe) {
            Address[] invalid = sfe.getInvalidAddresses();
            if (invalid != null && invalid.length > 0) {
                return SendResult.fatal("INVALID_ADDRESS", "收件地址无效或被拒收: " + safeAddr(invalid));
            }
            Address[] validUnsent = sfe.getValidUnsentAddresses();
            if (validUnsent != null && validUnsent.length > 0) {
                return SendResult.fatal("RECIPIENT_REJECTED", "收件人被拒收: " + safeAddr(validUnsent));
            }
        }
        String text = (e.getMessage() == null ? "" : e.getMessage()).toLowerCase();
        if (text.contains("550") || text.contains("551") || text.contains("553")
                || text.contains("mailbox") || text.contains("user unknown")
                || text.contains("no such user")) {
            return SendResult.fatal("MAILBOX_REJECTED", "收件方拒收: " + truncate(e.getMessage()));
        }
        if (text.contains("too many") || text.contains("rate") || text.contains("throttl")) {
            return SendResult.retryable("SMTP_RATE_LIMITED", "服务商限流: " + truncate(e.getMessage()));
        }
        if (root instanceof java.net.ConnectException || root instanceof java.net.SocketTimeoutException
                || root instanceof java.net.UnknownHostException) {
            return SendResult.retryable("SMTP_UNREACHABLE",
                    "SMTP 不可达: " + root.getClass().getSimpleName() + " " + truncate(root.getMessage()));
        }
        // 默认按可重试处理：宁可多试一次也不要误判丢掉一封
        return SendResult.retryable("SMTP_ERROR", "SMTP 发送失败: " + truncate(e.getMessage()));
    }

    private Properties buildProps() {
        Properties p = new Properties();
        p.put("mail.transport.protocol", "smtp");
        p.put("mail.smtp.host", host);
        p.put("mail.smtp.port", String.valueOf(port));
        p.put("mail.smtp.auth", "true");
        p.put("mail.smtp.connectiontimeout", String.valueOf(connectionTimeout));
        p.put("mail.smtp.timeout", String.valueOf(readTimeout));
        p.put("mail.smtp.writetimeout", String.valueOf(readTimeout));
        if (ssl) {
            p.put("mail.smtp.ssl.enable", "true");
            p.put("mail.smtp.socketFactory.port", String.valueOf(port));
            p.put("mail.smtp.socketFactory.class", "javax.net.ssl.SSLSocketFactory");
        }
        if (starttls) {
            p.put("mail.smtp.starttls.enable", "true");
            p.put("mail.smtp.starttls.required", "true");
        }
        return p;
    }

    private static String safeAddr(Address[] addrs) {
        return addrs.length == 0 ? "" : Mask.email(addrs[0].toString());
    }

    /**
     * 地址语法错误识别（评审 P2-3）。
     *
     * jakarta.mail 对非法地址抛两种异常：
     * - {@code AddressException}（继承 MessagingException）：直接指出 "Missing domain"/"Illegal address"
     * - {@code MessagingException} 包装、message 里带 "Missing domain"/"Illegal address"/"Strict"
     * 两种都必须判为**不可重试**，否则重试永远不可能成功。
     */
    static boolean isAddressSyntaxError(Throwable t) {
        if (t == null) return false;
        if (t instanceof AddressException) return true;
        String msg = t.getMessage();
        if (msg == null) return false;
        String lower = msg.toLowerCase();
        return lower.contains("missing domain")
                || lower.contains("illegal address")
                || lower.contains("strict email")
                || lower.contains("missing local")
                || lower.contains("bad address")
                || lower.contains("address is missing");
    }

    private static String truncate(String s) {
        if (s == null) return "";
        return s.length() <= 200 ? s : s.substring(0, 200) + "...";
    }
}
