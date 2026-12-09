package com.mailops.demo.mail;

import org.springframework.stereotype.Component;

/**
 * 无凭据时的默认通道（架构方案 3.4：mail.provider=mock）。
 * 不发起任何网络请求，返回伪 message id；批次 mode=simulated。
 */
@Component
public class MockSender implements MailSender {

    @Override
    public String provider() {
        return "mock";
    }

    @Override
    public boolean isConfigured() {
        return true;
    }

    @Override
    public String configError() {
        return null;
    }

    @Override
    public SendResult send(SendRequest req) {
        Placeholders.assertNoResidual(req.html(), req.to());
        Placeholders.assertUnsubscribePresent(req.html());
        // 伪 message id：mock-<idempotencyKey>，便于回写与关联
        return SendResult.ok("mock-" + (req.idempotencyKey() == null ? "x" : req.idempotencyKey()));
    }
}
