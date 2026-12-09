package com.mailops.demo.mail;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 通道层三个实现的行为契约：
 * - 残留 ${ 必须拒绝投递（M4-AC3），且不可重试
 * - 退订链接缺失必须拒绝（合规硬要求）
 * - mock 不发网络请求，永远返回成功
 */
class MailSenderTest {

    private final MockSender mock = new MockSender();
    private final SmtpSender smtp = new SmtpSender("", 465, "", "", true, false, 5000, 10000);
    private final DirectMailSender direct = new DirectMailSender(
            "https://dm.aliyuncs.com", "", "", "cn-hangzhou",
            "no-reply@example.com", "Milly Studio");

    private static MailSender.SendRequest req(String html) {
        return new MailSender.SendRequest(
                "a@example.com", "主题", html, "纯文本",
                "no-reply@example.com", "Milly", Map.of(), "b1:u1");
    }

    @Test
    @DisplayName("mock 通道：合法正文直接成功，返回伪 msgId")
    void mockAcceptsValidHtml() {
        // mock 不负责占位符替换（那是 Personalizer 的事），收到的是已替换好的正文
        String html = "<a href=\"https://h/api/unsubscribe?u=1&b=1&token=t\">退订</a><p>你好</p>";
        var r = mock.send(req(html));
        assertTrue(r.success());
        assertNotNull(r.providerMsgId());
        assertTrue(r.providerMsgId().startsWith("mock-"));
    }

    @Test
    @DisplayName("mock 通道：残留 ${ 拒绝投递（M4-AC3），不可重试")
    void mockRejectsResidualPlaceholder() {
        String html = "<p>你好 ${nickname}，点 <a href=\"${unsubscribeUrl}\">退订</a></p>";
        assertThrows(TemplatePlaceholderException.class, () -> mock.send(req(html)));
    }

    @Test
    @DisplayName("mock 通道：缺少退订链接拒绝投递（合规）")
    void mockRejectsMissingUnsubscribe() {
        String html = "<p>你好，这是没有退订链接的正文</p>";
        assertThrows(TemplatePlaceholderException.class, () -> mock.send(req(html)));
    }

    @Test
    @DisplayName("SmtpSender 无凭据时不就绪（驱动降级为模拟）")
    void smtpNotConfiguredWithoutCreds() {
        assertFalse(smtp.isConfigured());
        assertNotNull(smtp.configError());
    }

    @Test
    @DisplayName("DirectMailSender 无凭据时不就绪")
    void directMailNotConfiguredWithoutCreds() {
        assertFalse(direct.isConfigured());
        assertNotNull(direct.configError());
    }
}
