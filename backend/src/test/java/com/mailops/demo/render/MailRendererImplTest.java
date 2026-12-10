package com.mailops.demo.render;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 渲染器是"预览即实发"的唯一来源，这里的断言就是那条承诺的证据。
 */
class MailRendererImplTest {

    private final MailRendererImpl r = new MailRendererImpl();

    private static Blocks.Brand brand() {
        Blocks.Brand b = new Blocks.Brand();
        b.type = "brand"; b.id = "brand"; b.order = 0;
        b.brandName = "MILLY"; b.title = "年度礼遇"; b.subtitle = "限时 7 天";
        return b;
    }

    private static Blocks.Text text(String content) {
        Blocks.Text b = new Blocks.Text();
        b.type = "text"; b.id = "t1"; b.order = 10; b.content = content;
        return b;
    }

    private static Blocks.Footer footer() {
        Blocks.Footer b = new Blocks.Footer();
        b.type = "footer"; b.id = "footer"; b.order = 100;
        b.copyright = "© 2026 Milly"; b.unsubscribeText = "点此退订";
        b.privacyUrl = "https://example.com/privacy";
        return b;
    }

    @Test
    @DisplayName("品牌头部与页脚正常渲染")
    void rendersBrandAndFooter() {
        var out = r.render(List.of(brand(), footer()));
        assertTrue(out.html().contains("MILLY"));
        assertTrue(out.html().contains("年度礼遇"));
        assertTrue(out.html().contains("© 2026 Milly"));
        assertTrue(out.warnings().isEmpty(), "完整骨架不应有告警");
    }

    @Test
    @DisplayName("停用模块不渲染，但静默忽略不告警")
    void skipsDisabledBlocks() {
        Blocks.Text off = text("不该出现的文案");
        off.on = false;
        var out = r.render(List.of(brand(), off, footer()));
        assertFalse(out.html().contains("不该出现的文案"));
        assertTrue(out.warnings().isEmpty());
    }

    @Test
    @DisplayName("品牌头部永远在首位，页脚永远在末位（即使 order 写反）")
    void enforcesPinnedPositions() {
        Blocks.Text mid = text("正文");
        Blocks.Brand b = brand(); b.order = 999;
        Blocks.Footer f = footer(); f.order = -5;

        String html = r.render(List.of(mid, b, f)).html();
        int iBrand = html.indexOf("MILLY");
        int iText  = html.indexOf("正文");
        int iFoot  = html.indexOf("© 2026 Milly");

        assertTrue(iBrand < iText, "品牌头部必须在正文之前");
        assertTrue(iText < iFoot, "正文必须在页脚之前");
    }

    @Test
    @DisplayName("多个品牌头部只渲染第一个，并给出告警")
    void keepsOnlyFirstBrand() {
        Blocks.Brand second = brand();
        second.title = "第二个标题";
        var out = r.render(List.of(brand(), second, footer()));
        assertFalse(out.html().contains("第二个标题"));
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("多个品牌头部")));
    }

    @Test
    @DisplayName("用户输入必须被 HTML 转义，不能形成 XSS")
    void escapesUserInput() {
        String html = r.render(List.of(
                text("<script>alert('xss')</script>"), footer())).html();
        assertFalse(html.contains("<script>alert"));
        assertTrue(html.contains("&lt;script&gt;"));
    }

    @Test
    @DisplayName("缺少品牌头部和页脚时报警，不静默通过")
    void warnsOnMissingComplianceBlocks() {
        var out = r.render(List.of(text("只有正文")));
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("品牌头部")));
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("页脚")));
    }

    @Test
    @DisplayName("按钮文案有值但链接为空时不渲染，并告警")
    void refusesButtonWithoutUrl() {
        Blocks.Text t = text("正文");
        t.ctaText = "立即查看";
        t.ctaUrl = "";
        var out = r.render(List.of(brand(), t, footer()));
        assertFalse(out.html().contains("立即查看"));
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("立即查看")));
    }

    @Test
    @DisplayName("退订链接保留占位符，不在渲染阶段固化")
    void keepsUnsubscribePlaceholder() {
        String html = r.render(List.of(brand(), footer())).html();
        assertTrue(html.contains("${unsubscribeUrl}"), "退订链接须在逐用户发送时替换");
    }

    @Test
    @DisplayName("字号越界被夹到合法区间")
    void clampsFontSize() {
        Blocks.Text t = text("正文");
        t.fontSize = 999;
        String html = r.render(List.of(brand(), t, footer())).html();
        assertTrue(html.contains("font-size:24px"), "超过 24 应夹到 24");
        assertFalse(html.contains("font-size:999px"));
    }

    @Test
    @DisplayName("输出为 table 布局且 600px 定宽，兼容邮件客户端")
    void usesTableLayoutForEmailClients() {
        String html = r.render(List.of(brand(), footer())).html();
        assertTrue(html.contains("<table"), "邮件必须用 table 布局");
        assertTrue(html.contains("width=\"600\""), "须为 600px 定宽");
        assertFalse(html.contains("<style"), "不得输出 style 标签，客户端会剥离");
    }

    @Test
    @DisplayName("空 blocks 不抛异常，只给合规告警")
    void handlesEmptyInput() {
        var out = r.render(List.of());
        assertNotNull(out.html());
        assertEquals(2, out.warnings().size());
    }

    @Test
    @DisplayName("图文模块：填了图片地址就渲染 <img>，没填就占位并给告警")
    void rendersMediaWithRealImageOrPlaceholder() {
        Blocks.Media m = new Blocks.Media();
        m.type = "media"; m.id = "m1"; m.order = 50;
        m.layout = "single"; m.imageUrl = "https://cdn.example.com/a.png"; m.altText = "活动图";

        var withImg = r.render(List.of(brand(), m, footer())).html();
        assertTrue(withImg.contains("<img"), "有图必须渲染 img 标签");
        assertTrue(withImg.contains("https://cdn.example.com/a.png"), "图片地址必须进 src");
        assertTrue(withImg.contains("活动图"), "alt 文本必须进标签");
        assertFalse(withImg.contains("未选择图片"), "有图时不得出现占位文案");

        Blocks.Media empty = new Blocks.Media();
        empty.type = "media"; empty.id = "m2"; empty.order = 50;
        empty.layout = "single";

        var out = r.render(List.of(brand(), empty, footer()));
        assertTrue(out.html().contains("未选择图片"), "无图时必须出现占位提示");
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("尚未选择图片")),
                "无图时必须在合规提示里说明，否则运营会以为已经放图了");
    }

    @Test
    @DisplayName("图文模块：双图布局渲染两张图，且危险协议被丢弃")
    void rendersDoubleMediaAndRejectsBadScheme() {
        Blocks.Media m = new Blocks.Media();
        m.type = "media"; m.id = "m1"; m.order = 50;
        m.layout = "double";
        m.imageUrl = "https://cdn.example.com/left.jpg";
        m.imageUrl2 = "javascript:alert(1)";   // 危险协议必须被 safeHref 拦掉

        var out = r.render(List.of(brand(), m, footer()));
        String html = out.html();
        assertTrue(html.contains("left.jpg"), "左图必须渲染");
        assertFalse(html.contains("javascript:"), "javascript: 协议必须被丢弃");
        assertTrue(out.warnings().stream().anyMatch(w -> w.contains("不可用")),
                "被丢弃的图片地址必须给告警");
    }

    @Test
    @DisplayName("图文模块：站内上传的相对路径可放行（邮件客户端可直连取图）")
    void allowsRelativeAssetUrl() {
        Blocks.Media m = new Blocks.Media();
        m.type = "media"; m.id = "m1"; m.order = 50;
        m.layout = "single";
        m.imageUrl = "/api/assets/20261210/abc123.png";

        String html = r.render(List.of(brand(), m, footer())).html();
        assertTrue(html.contains("/api/assets/20261210/abc123.png"), "站内相对路径必须放行");
    }
}