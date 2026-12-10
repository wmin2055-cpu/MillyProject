package com.mailops.demo.service;

import com.mailops.demo.auth.Role;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 确定性逻辑的单元测试（不依赖数据库）：
 * - 限速 pacing 算法的窗口上限（M3-AC1 的算法证据）
 * - 退避间隔序列（M5-AC1）
 * - 退订令牌 HMAC 与验签（M4-AC5）
 * - 逐封占位符替换与残留拦截（M4-AC3）
 * - 角色权限矩阵（M1-AC3）
 */
class CoreLogicTest {

    // ---------- 限速：预约式 pacing 不是令牌桶 ----------

    @Test
    @DisplayName("10000 封/小时：任意 60 秒窗口最多 10000/60≈166 封量级的理论值，单秒不超 3 封")
    void pacingWindowMath() {
        // 10000/小时 → 间隔 0.36 秒；60 秒窗口理论放行 floor(60/0.36)=166 封
        assertEquals(166, RateGate.maxInWindow(10000, 60));
        // 1000/小时 → 间隔 3.6 秒；60 秒窗口最多 16 封（不会像令牌桶那样突发）
        assertEquals(16, RateGate.maxInWindow(1000, 60));
        // 3600/小时 → 每 1 秒 1 封，60 秒窗口正好 60 封
        assertEquals(60, RateGate.maxInWindow(3600, 60));
    }

    @Test
    @DisplayName("限速参数越界时被钳制，不会把 next_at 推成天文数字")
    void pacingClampsRate() {
        assertEquals(1, RateGate.clampRate(0));
        assertEquals(1, RateGate.clampRate(-5));
        assertEquals(1_000_000, RateGate.clampRate(Integer.MAX_VALUE));
    }

    // ---------- 重试退避 ----------

    @Test
    @DisplayName("退避 1 / 5 / 15 分钟，第 4 次失败进死信（M5-AC1）")
    void backoffSequence() {
        assertEquals(1, RecipientWriter.backoffMinutes(1));
        assertEquals(5, RecipientWriter.backoffMinutes(2));
        assertEquals(15, RecipientWriter.backoffMinutes(3));
        assertEquals(15, RecipientWriter.backoffMinutes(4));
    }

    // ---------- 退订令牌 ----------

    @Test
    @DisplayName("退订令牌对同一 (user,batch) 稳定，改任一参数验签即失败（M4-AC5）")
    void unsubscribeTokenBinding() {
        Personalizer p = new Personalizer("test-secret-0123456789ab", "http://127.0.0.1:8080");
        String t = p.unsubscribeToken(42, 7);
        assertEquals(t, p.unsubscribeToken(42, 7), "同一对参数必须生成同一令牌");
        assertTrue(p.verifyToken(t, 42, 7));
        assertFalse(p.verifyToken(t, 43, 7), "篡改 userId 必须验签失败");
        assertFalse(p.verifyToken(t, 42, 8), "篡改 batchId 必须验签失败");
        assertFalse(p.verifyToken(null, 42, 7));
        assertFalse(p.verifyToken("bogus", 42, 7));
    }

    @Test
    @DisplayName("退订令牌与密钥绑定：换密钥即失效")
    void unsubscribeTokenSecretBound() {
        Personalizer a = new Personalizer("secret-aaaaaaaaaaaaaaaa", "http://x");
        Personalizer b = new Personalizer("secret-bbbbbbbbbbbbbb", "http://x");
        String t = a.unsubscribeToken(1, 1);
        assertTrue(a.verifyToken(t, 1, 1));
        assertFalse(b.verifyToken(t, 1, 1));
    }

    @Test
    @DisplayName("退订链接是绝对 URL，带 u/b/token 三参数")
    void unsubscribeUrlShape() {
        Personalizer p = new Personalizer("test-secret-0123456789ab", "http://127.0.0.1:8080/");
        String url = p.unsubscribeUrl(9, 3);
        assertTrue(url.startsWith("http://127.0.0.1:8080/api/unsubscribe?u=9&b=3&token="));
        // 结尾斜杠被规范化，不会出现双斜杠
        assertFalse(url.contains("8080//"));
    }

    // ---------- 逐封替换 ----------

    @Test
    @DisplayName("逐封替换：昵称被 HTML 转义，退订链接指向该用户该批次（M4-AC4）")
    void personalizationReplacesAndEscapes() {
        Personalizer p = new Personalizer("test-secret-0123456789ab", "http://h");
        String html = "<p>${nickname}</p><a href=\"${unsubscribeUrl}\">退订</a>";
        String out = p.render(html, 5, 2, "<script>alert(1)</script>", "a@b.com");
        assertFalse(out.contains("<script>"), "昵称里的标签必须被转义");
        assertTrue(out.contains("&lt;script&gt;"));
        assertTrue(out.contains("http://h/api/unsubscribe?u=5&b=2&token="));
        assertFalse(out.contains("${"), "不允许残留占位符");
    }

    @Test
    @DisplayName("渲染后仍有未知占位符 → 抛异常，不投递半渲染报文（M4-AC3）")
    void personalizationRejectsUnknownPlaceholder() {
        Personalizer p = new Personalizer("test-secret-0123456789ab", "http://h");
        String html = "<p>${unknownVar}</p><a href=\"${unsubscribeUrl}\">退订</a>";
        assertThrows(com.mailops.demo.mail.TemplatePlaceholderException.class,
                () -> p.render(html, 1, 1, "n", "a@b.com"));
    }

    @Test
    @DisplayName("渲染后缺少退订链接 → 抛异常（合规硬要求）")
    void personalizationRequiresUnsubscribe() {
        Personalizer p = new Personalizer("test-secret-0123456789ab", "http://h");
        assertThrows(com.mailops.demo.mail.TemplatePlaceholderException.class,
                () -> p.render("<p>正文</p>", 1, 1, "n", "a@b.com"));
    }

    // ---------- 脱敏 ----------

    @Test
    @DisplayName("邮箱脱敏：只露首字符与域名（S3-AC3）")
    void maskEmail() {
        assertEquals("a***@example.com", com.mailops.demo.mail.Mask.email("alice@example.com"));
        assertEquals("a***@example.com", com.mailops.demo.mail.Mask.email("a@example.com"));
        // 非法输入不抛异常，返回占位符
        assertNotNull(com.mailops.demo.mail.Mask.email(""));
        assertNotNull(com.mailops.demo.mail.Mask.email(null));
        assertFalse(com.mailops.demo.mail.Mask.email("alice@example.com").contains("alice"));
    }

    // ---------- 角色权限 ----------

    @Test
    @DisplayName("角色权限：viewer 只读，operator 不能改阈值/删批次，admin 全权（M1-AC3）")
    void rolePermissions() {
        assertTrue(Role.VIEWER.has("campaign:read"));
        assertFalse(Role.VIEWER.has("campaign:send"));
        assertFalse(Role.VIEWER.has("segment:manage"));

        assertTrue(Role.OPERATOR.has("campaign:send"));
        assertTrue(Role.OPERATOR.has("template:write"));
        assertTrue(Role.OPERATOR.has("batch:retry"));
        assertFalse(Role.OPERATOR.has("segment:manage"), "运营不能改分类阈值");
        assertFalse(Role.OPERATOR.has("batch:delete"), "运营不能删批次");

        assertTrue(Role.ADMIN.has("segment:manage"));
        assertTrue(Role.ADMIN.has("batch:delete"));
        assertTrue(Role.ADMIN.has("audit:read"));
    }

    @Test
    @DisplayName("未知角色字符串回退为最小权限（fail-closed）")
    void unknownRoleIsFailClosed() {
        Role r = Role.of("superuser-evil");
        assertEquals(Role.VIEWER, r);
        assertFalse(r.has("campaign:send"));
    }

    // ---------- 纯文本兜底 ----------

    @Test
    @DisplayName("纯文本兜底去掉标签与脚本内容")
    void stripHtml() {
        String text = SendExecutor.stripHtml("<div><style>p{}</style><p>你好 <b>世界</b></p></div>");
        assertTrue(text.contains("你好"));
        assertTrue(text.contains("世界"));
        assertFalse(text.contains("<"));
        assertFalse(text.contains("p{}"));
    }

    @Test
    @DisplayName("发件人解析：'Name <addr@x>' → addr@x，纯地址原样返回")
    void senderAddressParsing() {
        assertEquals("a@b.com", SendExecutor.senderAddress("Milly <a@b.com>"));
        assertEquals("a@b.com", SendExecutor.senderAddress("a@b.com"));
        assertEquals("a@b.com", SendExecutor.senderAddress("  a@b.com  "));
        assertNull(SendExecutor.senderAddress(null));
        assertNull(SendExecutor.senderAddress(""));
    }

    // ---------- 回调事件归一 ----------

    @Test
    @DisplayName("回调事件类型归一：DirectMail status 0/2/3/4 映射到 delivered/bounce/complaint")
    void callbackEventNormalization() {
        assertEquals("delivered", com.mailops.demo.api.ProviderCallbackController
                .normalizeEventType(null, 0));
        assertEquals("bounce", com.mailops.demo.api.ProviderCallbackController
                .normalizeEventType(null, 2));
        assertEquals("bounce", com.mailops.demo.api.ProviderCallbackController
                .normalizeEventType(null, 4));
        assertEquals("complaint", com.mailops.demo.api.ProviderCallbackController
                .normalizeEventType(null, 3));
        assertEquals("delivered", com.mailops.demo.api.ProviderCallbackController
                .normalizeEventType("Delivered", null));
        assertEquals("bounce", com.mailops.demo.api.ProviderCallbackController
                .normalizeEventType("HARD_BOUNCE", null));
        assertNull(com.mailops.demo.api.ProviderCallbackController
                .normalizeEventType("unknown-thing", null));
    }

    // ---------- HMAC 参照实现（防止退订令牌实现漂移） ----------

    @Test
    @DisplayName("退订令牌 = Base64URL(HMAC-SHA256('user:batch'))，与外部实现可互通")
    void unsubscribeTokenMatchesReferenceHmac() throws Exception {
        String secret = "ref-secret-0123456789";
        Personalizer p = new Personalizer(secret, "http://h");
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expected = Base64.getEncoder()
                .encodeToString(mac.doFinal("11:22".getBytes(StandardCharsets.UTF_8)))
                .replace("=", "").replace("+", "-").replace("/", "_");
        assertEquals(expected, p.unsubscribeToken(11, 22));
    }

    // ---------- 演示数据源开关（M2-AC7，fail-closed） ----------

    @Test
    @DisplayName("M2-AC7：未配置 mail.allow-demo-source 时演示数据源为禁止（fail-closed）")
    void demoSourceDefaultsToDenied() {
        assertFalse(DemoSourcePolicy.parse(null), "未配置必须视为禁止，否则生产静默发错人");
        assertFalse(new DemoSourcePolicy((String) null).allowed());
        // 拒绝时抛出 422 VALIDATION_FAILED，且错误信息里带上可执行的修复指引
        ApiException e = assertThrows(ApiException.class,
                () -> new DemoSourcePolicy((String) null).assertAllowed("提交群发"));
        assertEquals(422, e.status());
        assertEquals("VALIDATION_FAILED", e.code());
        assertTrue(e.getMessage().contains("MAIL_ALLOW_DEMO_SOURCE"), "错误信息要告诉运维怎么开");
        assertTrue(e.getMessage().contains("M2-AC7"));
    }

    @Test
    @DisplayName("M2-AC7：只有显式 true 才放行；模糊值（yes/1/空串/拼错）一律禁止")
    void demoSourceOnlyExplicitTrue() {
        assertTrue(DemoSourcePolicy.parse("true"));
        assertTrue(DemoSourcePolicy.parse(" TRUE "), "忽略大小写与首尾空白");
        assertTrue(new DemoSourcePolicy("true").allowed());

        assertFalse(DemoSourcePolicy.parse("false"));
        assertFalse(DemoSourcePolicy.parse(""), "空串不能当 true");
        assertFalse(DemoSourcePolicy.parse("yes"));
        assertFalse(DemoSourcePolicy.parse("1"));
        assertFalse(DemoSourcePolicy.parse("ture"), "拼写错误不能放行");
    }

    @Test
    @DisplayName("M2-AC7：显式开启后不再拦截（演示环境需要能提交）")
    void demoSourceAllowsWhenExplicitlyEnabled() {
        DemoSourcePolicy p = new DemoSourcePolicy("true");
        assertDoesNotThrow(() -> p.assertAllowed("提交群发"));
    }
}