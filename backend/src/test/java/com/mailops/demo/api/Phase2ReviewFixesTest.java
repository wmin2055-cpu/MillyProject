package com.mailops.demo.api;

import com.mailops.demo.service.ApiException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 二期评审缺陷的回归测试（B-1 ~ B-8、P2-2、S-8 等）。
 *
 * 这些用例都是纯逻辑/静态方法级，不依赖数据库与 Spring 上下文，因此能在
 * `mvn test` 里稳定跑（verify.sh 里的端到端断言负责验证"真机"行为）。
 */
class Phase2ReviewFixesTest {

    // ==================== B-1 回执验签 fail-closed ====================

    @Test
    @DisplayName("B-1 未配置回调密钥时，任何签名都不通过（fail-closed）")
    void callbackRejectsWhenSecretMissing() {
        // 直接构造只带空密钥的验签器：用静态方法验证签名计算，
        // 并用 isSignatureValid 的等价逻辑确认"空密钥 → 永不通过"
        assertNull(ProviderCallbackController.computeSignature("", "body"));
        assertNull(ProviderCallbackController.computeSignature(null, "body"));
        assertNull(ProviderCallbackController.computeSignature("   ", "body"));
    }

    @Test
    @DisplayName("B-1 签名覆盖原始字节：Base64 与 hex 两种形式都可用")
    void signatureCoversRawBody() {
        String secret = "callback-secret-0123456789";
        String body = "{\"eventType\":\"delivered\",\"msgId\":\"m-1\",\"endTime\":\"2026-12-09 06:00:00\"}";
        String b64 = ProviderCallbackController.computeSignature(secret, body);
        String hex = ProviderCallbackController.computeSignatureHex(secret, body);
        assertNotNull(b64);
        assertNotNull(hex);
        assertTrue(b64.length() > 20);
        assertEquals(64, hex.length(), "hex 形式是 32 字节 × 2");
        // 关键：原文改动一个字符，签名必须不同（说明签的是原始字节，不是重新序列化的结构）
        assertNotEquals(b64, ProviderCallbackController.computeSignature(secret, body + " "));
    }

    @Test
    @DisplayName("B-1 事件类型归一：未知类型返回 null，由调用方拒绝")
    void unknownEventTypeRejected() {
        assertNull(ProviderCallbackController.normalizeEventType("nonsense", null));
        assertNull(ProviderCallbackController.normalizeEventType(null, 99));
        assertEquals("delivered", ProviderCallbackController.normalizeEventType("delivered", null));
        assertEquals("bounce", ProviderCallbackController.normalizeEventType("HARD_BOUNCE", null));
        assertEquals("complaint", ProviderCallbackController.normalizeEventType(null, 3));
    }

    // ==================== B-3 href 协议白名单 ====================

    @Test
    @DisplayName("B-3 javascript:/data:/vbscript: 一律丢弃，并写告警")
    void rejectsDangerousSchemes() {
        var w = new java.util.ArrayList<String>();
        assertNull(MailRendererImplAccess.safeHref("javascript:alert(1)", w, "按钮"));
        assertNull(MailRendererImplAccess.safeHref("JavaScript:alert(1)", w, "按钮"));
        assertNull(MailRendererImplAccess.safeHref("java\tscript:alert(1)", w, "按钮"));
        assertNull(MailRendererImplAccess.safeHref("data:text/html;base64,PHNjcmlwdD4=", w, "按钮"));
        assertNull(MailRendererImplAccess.safeHref("vbscript:msgbox(1)", w, "按钮"));
        assertNull(MailRendererImplAccess.safeHref("file:///etc/passwd", w, "按钮"));
        assertEquals(6, w.size(), "每个被丢弃的链接都要留一条告警");
        assertTrue(w.get(0).contains("白名单"));
    }

    @Test
    @DisplayName("B-3 http/https/mailto/tel 与站内相对路径放行")
    void allowsSafeSchemes() {
        var w = new java.util.ArrayList<String>();
        assertEquals("https://example.com/a?b=1",
                MailRendererImplAccess.safeHref("https://example.com/a?b=1", w, "x"));
        assertEquals("http://example.com", MailRendererImplAccess.safeHref("http://example.com", w, "x"));
        assertEquals("mailto:a@b.com", MailRendererImplAccess.safeHref("mailto:a@b.com", w, "x"));
        assertEquals("tel:+8610000000000", MailRendererImplAccess.safeHref("tel:+8610000000000", w, "x"));
        assertEquals("/api/unsubscribe?u=1", MailRendererImplAccess.safeHref("/api/unsubscribe?u=1", w, "x"));
        assertEquals("#top", MailRendererImplAccess.safeHref("#top", w, "x"));
        assertTrue(w.isEmpty(), "合法链接不应产生告警");
    }

    @Test
    @DisplayName("B-3 无 scheme 的裸域名不放行（避免相对路径歧义）")
    void rejectsSchemeLessHost() {
        var w = new java.util.ArrayList<String>();
        assertNull(MailRendererImplAccess.safeHref("example.com/path", w, "x"));
    }

    // ==================== P2-2 字段级校验 ====================

    @Test
    @DisplayName("P2-2 超长字段在校验层被拒（不是撞 DB 列宽变 500）")
    void rejectsOverlongFields() {
        assertEquals(1, CampaignControllerAccess.checkLength("subject", "a".repeat(256), 255).size());
        assertEquals(0, CampaignControllerAccess.checkLength("subject", "a".repeat(255), 255).size());
        assertEquals(0, CampaignControllerAccess.checkLength("subject", null, 255).size());
    }

    @Test
    @DisplayName("P2-2 scheduledAt 解析：带偏移/不带偏移/日期/非法")
    void parsesScheduledAt() {
        assertNotNull(CampaignControllerAccess.parseScheduledAt("2026-12-09T10:00:00+08:00"));
        // 不带偏移按 Asia/Shanghai 解释，与服务器时区无关
        assertEquals(java.time.OffsetDateTime.parse("2026-12-09T10:00:00+08:00"),
                CampaignControllerAccess.parseScheduledAt("2026-12-09T10:00:00"));
        assertEquals(java.time.OffsetDateTime.parse("2026-12-09T10:00:00+08:00"),
                CampaignControllerAccess.parseScheduledAt("2026-12-09 10:00:00"));
        assertEquals(java.time.OffsetDateTime.parse("2026-12-09T00:00:00+08:00"),
                CampaignControllerAccess.parseScheduledAt("2026-12-09"));
        assertNull(CampaignControllerAccess.parseScheduledAt("not-a-date"));
    }

    // ==================== B-7 批次号格式 ====================

    @Test
    @DisplayName("B-7 批次号序号至少两位，超过 99 不冲突")
    void batchNoFormat() {
        assertEquals("B20261210-01", BatchNoFormat.format("20261210", 1));
        assertEquals("B20261210-09", BatchNoFormat.format("20261210", 9));
        assertEquals("B20261210-10", BatchNoFormat.format("20261210", 10));
        assertEquals("B20261210-99", BatchNoFormat.format("20261210", 99));
        assertEquals("B20261210-100", BatchNoFormat.format("20261210", 100));
        assertEquals("B20261210-1234", BatchNoFormat.format("20261210", 1234));
    }

    // ==================== B-8 幂等键 ====================

    @Test
    @DisplayName("B-8 显式 requestId 优先于内容哈希，且同内容哈希稳定")
    void idempotencyKeyPrecedence() {
        var body = body("n", "s", "a@b.com", java.util.List.of("high"), java.util.List.of());
        String hashed = IdempotencyKey.of(null, body);
        assertTrue(hashed.startsWith("h:"), "无显式键时用内容哈希");
        assertEquals(hashed, IdempotencyKey.of("   ", body), "空白显式键等同未提供");
        // 同一报文两次算出的哈希必须一致（否则重试去重就失效）
        assertEquals(hashed, IdempotencyKey.of(null, body));

        assertTrue(IdempotencyKey.of("abc-123", body).startsWith("k:abc-123"),
                "有显式键时优先用它，不再算内容哈希");
        // 内容不同 → 哈希不同（不同报文各自成批，这是 O-01 澄清后的口径）
        var other = body("n2", "s", "a@b.com", java.util.List.of("high"), java.util.List.of());
        assertNotEquals(hashed, IdempotencyKey.of(null, other));
    }

    private static Map<String, Object> body(String name, String subject, String sender,
                                            java.util.List<String> segs, java.util.List<Object> picked) {
        Map<String, Object> m = new java.util.HashMap<>();
        m.put("name", name);
        m.put("subject", subject);
        m.put("sender", sender);
        m.put("type", "营销转化");
        m.put("rate", 1000);
        m.put("priority", "normal");
        m.put("scheduleType", "now");
        m.put("segments", segs);
        m.put("pickedUsers", picked);
        m.put("excludeRules", new java.util.HashMap<String, Object>());
        m.put("blocks", java.util.List.of());
        return m;
    }

    // ==================== S-8 占位符单次扫描 ====================

    @Test
    @DisplayName("S-8 昵称里含 ${email} 字样不会被二次替换，而是直接拒发（fail-closed）")
    void nicknameIsNotReinterpretedAsTemplate() {
        var p = new com.mailops.demo.service.Personalizer(
                "test-secret-0123456789ab", "http://127.0.0.1:8080");
        String html = "<a href=\"${unsubscribeUrl}\">退订</a> Hi ${nickname}!";
        // 单次扫描替换：只替换模板里的占位符，昵称内容原样写入。
        // 于是最终 HTML 里出现字面量 ${email}，被 Placeholders.assertNoResidual 拦下 → 拒发。
        // 这个结果是对的：比起"把用户数据当模板再替换一遍"（S-8 的原始缺陷），
        // 宁可拒发这一封（运营能看到原因的失败），也不能让用户可控内容变成模板。
        var ex = assertThrows(com.mailops.demo.mail.TemplatePlaceholderException.class,
                () -> p.render(html, 7, 9, "用户${email}", "real@example.com"));
        assertTrue(ex.getMessage().contains("占位符"), "失败原因要说明是占位符残留");
    }

    @Test
    @DisplayName("S-8 昵称含普通字符（含 $ 但不构成占位符）正常替换")
    void nicknameWithDollarSignIsFine() {
        var p = new com.mailops.demo.service.Personalizer(
                "test-secret-0123456789ab", "http://127.0.0.1:8080");
        String rendered = p.render("<a href=\"${unsubscribeUrl}\">退订</a> Hi ${nickname}!",
                7, 9, "价格 $ 100", "real@example.com");
        assertTrue(rendered.contains("价格 $ 100"));
        assertTrue(rendered.contains("u=7"), "退订链接已替换");
        assertFalse(rendered.contains("${"), "不应有残留占位符");
    }

    // ==================== 退订密钥强校验（B-2） ====================

    @Test
    @DisplayName("B-2 退订密钥缺失/历史默认值/过短都拒绝启动")
    void unsubscribeSecretIsMandatory() {
        assertThrows(IllegalStateException.class,
                () -> com.mailops.demo.service.Personalizer.requireSecret(null));
        assertThrows(IllegalStateException.class,
                () -> com.mailops.demo.service.Personalizer.requireSecret(""));
        assertThrows(IllegalStateException.class,
                () -> com.mailops.demo.service.Personalizer.requireSecret("   "));
        assertThrows(IllegalStateException.class,
                () -> com.mailops.demo.service.Personalizer.requireSecret("dev-only-change-me-in-production"),
                "历史默认值已公开，必须拒绝");
        assertThrows(IllegalStateException.class,
                () -> com.mailops.demo.service.Personalizer.requireSecret("short"),
                "过短密钥必须拒绝");
        assertEquals("0123456789abcdef", com.mailops.demo.service.Personalizer.requireSecret("0123456789abcdef"));
    }

    // ==================== 供测试访问的窄接口（不扩大生产可见性） ====================

    static final class MailRendererImplAccess {
        static String safeHref(String raw, java.util.List<String> w, String where) {
            try {
                var m = com.mailops.demo.render.MailRendererImpl.class
                        .getDeclaredMethod("safeHref", String.class, java.util.List.class, String.class);
                m.setAccessible(true);
                return (String) m.invoke(null, raw, w, where);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static final class CampaignControllerAccess {
        static java.util.List<String> checkLength(String f, String v, int max) {
            try {
                var m = CampaignController.class
                        .getDeclaredMethod("checkLength", String.class, String.class, int.class);
                m.setAccessible(true);
                @SuppressWarnings("unchecked")
                var r = (java.util.List<String>) m.invoke(null, f, v, max);
                return r;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        static java.time.OffsetDateTime parseScheduledAt(String raw) {
            try {
                var m = CampaignController.class.getDeclaredMethod("parseScheduledAt", String.class);
                m.setAccessible(true);
                return (java.time.OffsetDateTime) m.invoke(null, raw);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    // ==================== 图片上传超限：不许退化成 500 ====================

    @Test
    @DisplayName("上传超限返回 422 而不是 500，且提示里说明 5MB 上限")
    void uploadTooLargeIsValidationNotServerError() {
        // 生产实测：传 6MB 图片返回 500「服务端异常，请联系管理员」。
        // 根因是 Spring 在 multipart 解析阶段就拒收（max-file-size=6MB），
        // 请求没进 Controller，AssetController 里的 5MB 判断轮不到执行，
        // MaxUploadSizeExceededException 落到 Exception 兜底 → 500。
        // 这条断言锁死「必须按输入不合法处理」。
        var handler = new GlobalExceptionHandler();
        var resp = handler.handleUploadTooLarge(
                new org.springframework.web.multipart.MaxUploadSizeExceededException(6 * 1024 * 1024));

        assertEquals(422, resp.getStatusCode().value(),
                "超限是用户输入问题，不是服务端故障，不能返 500");
        String body = String.valueOf(resp.getBody());
        assertTrue(body.contains("VALIDATION_FAILED"), "错误码应可被前端识别: " + body);
        assertTrue(body.contains("5MB"), "要告诉用户具体上限: " + body);
        assertFalse(body.contains("请联系管理员"),
                "不能出现「服务端异常，请联系管理员」这种误导文案: " + body);
    }

    static final class BatchNoFormat {
        static String format(String date, int seq) {
            try {
                var m = com.mailops.demo.service.BatchNumberAllocator.class
                        .getDeclaredMethod("format", String.class, int.class);
                m.setAccessible(true);
                return (String) m.invoke(null, date, seq);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    static final class IdempotencyKey {
        /** 只验证键的构造规则，不碰数据库 */
        static String of(String explicit, Map<String, Object> body) {
            var svc = new com.mailops.demo.service.SubmitIdempotency(null, 60);
            return svc.keyOf(explicit, body);
        }
    }
}