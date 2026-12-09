package com.mailops.demo.mail;

import java.util.Map;

/**
 * 通道层：单封投递，不重试、不限速、不碰批次状态。
 *
 * 三个实现：
 * - {@link MockSender}       无凭据时使用，不发网络请求
 * - {@link SmtpSender}       标准 SMTP（465/SSL 或 587/STARTTLS）
 * - {@link DirectMailSender} 阿里云 DirectMail HTTP API
 *
 * 与架构方案 3.1 的三层职责划分一致：本接口只负责"投递一封并回报结果"。
 */
public interface MailSender {

    /** 本次投递请求。正文已由调用方完成占位符替换，此处再做一次残留检查。 */
    record SendRequest(
        String to,
        String subject,
        String html,
        String textFallback,
        String from,
        String fromName,
        Map<String, String> headers,
        String idempotencyKey
    ) {}

    /**
     * 投递结果。
     * success=true 时 providerMsgId 非空；失败时 errorCode/errorMsg 必填，retryable 决定是否退避重试。
     */
    record SendResult(
        boolean success,
        String providerMsgId,
        String errorCode,
        String errorMsg,
        boolean retryable
    ) {
        public static SendResult ok(String msgId) {
            return new SendResult(true, msgId, null, null, false);
        }

        public static SendResult retryable(String code, String msg) {
            return new SendResult(false, null, code, msg, true);
        }

        public static SendResult fatal(String code, String msg) {
            return new SendResult(false, null, code, msg, false);
        }
    }

    /** 通道标识，写入 mail_recipient.provider */
    String provider();

    /** @return 是否已具备真实投递条件；false 表示只能降级为模拟发送 */
    boolean isConfigured();

    /** 配置缺失原因，暴露到 /api/health 的 mailConfigError 字段 */
    String configError();

    /** 单封投递。实现内部必须校验正文无残留 ${ 占位符。 */
    SendResult send(SendRequest req);
}
