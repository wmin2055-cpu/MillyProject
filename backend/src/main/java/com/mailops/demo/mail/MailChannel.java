package com.mailops.demo.mail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 通道选择与降级（架构方案 3.4）。
 *
 * 规则：
 * - mail.provider=mock         → mock，批次 mode=simulated
 * - mail.provider=smtp/directmail 且凭据齐全 → 真实投递，批次 mode=real
 * - mail.provider=smtp/directmail 但凭据缺失 → **启动不失败**，降级 mock，
 *   并在启动日志与 /api/health 标注 mailMode=simulated + mailConfigError
 *
 * 切换只改配置 mail.provider，不改业务代码。
 */
@Component
public class MailChannel {

    private static final Logger log = LoggerFactory.getLogger(MailChannel.class);

    private final MailSender configured;
    private final MailSender mock;
    private final String requestedProvider;
    private final boolean degraded;
    private final String configError;

    public MailChannel(@Value("${mail.provider:mock}") String provider,
                       MockSender mock,
                       SmtpSender smtp,
                       DirectMailSender directMail) {
        this.mock = mock;
        this.requestedProvider = provider == null ? "mock" : provider.trim().toLowerCase();
        Map<String, MailSender> registry = new LinkedHashMap<>();
        registry.put("mock", mock);
        registry.put("smtp", smtp);
        registry.put("directmail", directMail);

        MailSender picked = registry.get(this.requestedProvider);
        if (picked == null) {
            this.configured = mock;
            this.degraded = true;
            this.configError = "mail.provider 取值非法: " + provider + "（可选 mock/smtp/directmail），已降级为模拟发送";
            log.warn("邮件通道配置错误：{} — 已降级为模拟发送，不进行真实投递", this.configError);
        } else if (!picked.isConfigured()) {
            this.configured = mock;
            this.degraded = true;
            this.configError = picked.configError();
            log.warn("邮件通道 {} 凭据不完整（{}）— 已降级为模拟发送，不进行真实投递",
                    this.requestedProvider, configError);
        } else {
            this.configured = picked;
            this.degraded = false;
            this.configError = null;
            log.info("邮件通道已就绪：{}（真实投递模式）", this.requestedProvider);
        }
    }

    /** 实际用于投递的通道 */
    public MailSender sender() {
        return configured;
    }

    /** real / simulated，写入 mail_batch.mode */
    public String mode() {
        return degraded || "mock".equals(configured.provider()) ? "simulated" : "real";
    }

    public boolean isSimulated() {
        return "simulated".equals(mode());
    }

    public String provider() {
        return configured.provider();
    }

    public String requestedProvider() {
        return requestedProvider;
    }

    public String configError() {
        return configError;
    }

    /** 供 /api/health 展示的一句话说明 */
    public String describe() {
        if (degraded) {
            return "模拟发送（未真实投递，已降级）：" + configError;
        }
        if ("mock".equals(configured.provider())) {
            return "模拟发送（未真实投递）：mail.provider=mock";
        }
        return "真实投递：" + configured.provider();
    }
}
