package com.mailops.demo.render;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.util.*;

/**
 * 邮件渲染器：blocks -> HTML。全系统唯一渲染源。
 * 预览接口与群发提交调用同一个 render()，物理上不可能漂移。
 */
public class MailRendererImpl {

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "type", visible = true)
    @JsonSubTypes({
        @JsonSubTypes.Type(value = Blocks.Brand.class,     name = "brand"),
        @JsonSubTypes.Type(value = Blocks.Text.class,      name = "text"),
        @JsonSubTypes.Type(value = Blocks.Media.class,     name = "media"),
        @JsonSubTypes.Type(value = Blocks.Article.class,   name = "article"),
        @JsonSubTypes.Type(value = Blocks.Promo.class,     name = "promo"),
        @JsonSubTypes.Type(value = Blocks.Community.class, name = "community"),
        @JsonSubTypes.Type(value = Blocks.Footer.class,    name = "footer")
    })
    public interface MailBlock {
        String getType();
        String getId();
        boolean isOn();
        int getOrder();
    }

    public record Result(String html, List<String> warnings) {}

    public Result render(List<MailBlock> blocks) {
        List<String> warnings = new ArrayList<>();
        List<MailBlock> ordered = normalize(blocks, warnings);

        Document doc = Document.createShell("");
        doc.outputSettings().prettyPrint(false).escapeMode(org.jsoup.nodes.Entities.EscapeMode.base);

        Element body = doc.body();
        body.attr("style", "margin:0;padding:0;background:#170a1e;");

        Element wrapper = body.appendElement("table")
                .attr("width", "100%").attr("cellpadding", "0").attr("cellspacing", "0")
                .attr("border", "0").attr("bgcolor", "#170a1e")
                .attr("style", "width:100%;background:#170a1e;padding:24px 0;");
        Element cell = wrapper.appendElement("tr").appendElement("td").attr("align", "center");

        Element card = cell.appendElement("table")
                .attr("width", "600").attr("cellpadding", "0").attr("cellspacing", "0")
                .attr("border", "0").attr("bgcolor", "#251130")
                .attr("style", "width:600px;background:#251130;border-radius:10px;overflow:hidden;");

        for (MailBlock b : ordered) {
            Element td = card.appendElement("tr").appendElement("td");
            if (b instanceof Blocks.Brand x)          renderBrand(td, x, warnings);
            else if (b instanceof Blocks.Text x)      renderText(td, x, warnings);
            else if (b instanceof Blocks.Media x)     renderMedia(td, x, warnings);
            else if (b instanceof Blocks.Article x)   renderArticle(td, x, warnings);
            else if (b instanceof Blocks.Promo x)     renderPromo(td, x, warnings);
            else if (b instanceof Blocks.Community x) renderCommunity(td, x, warnings);
            else if (b instanceof Blocks.Footer x)    renderFooter(td, x, warnings);
        }

        String html = "<!DOCTYPE html><html><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"></head>"
                + doc.body().html() + "</html>";
        return new Result(html, warnings);
    }

    /** 位置与开关规则（PRD 4.2.1 + 第 7 节） */
    private List<MailBlock> normalize(List<MailBlock> blocks, List<String> w) {
        if (blocks == null) blocks = List.of();
        List<MailBlock> brands = new ArrayList<>(), footers = new ArrayList<>(), middles = new ArrayList<>();

        for (MailBlock b : blocks) {
            if (b == null || !b.isOn()) continue;   // 停用不渲染，配置保留
            switch (b.getType()) {
                case "brand" -> brands.add(b);
                case "footer" -> footers.add(b);
                default -> middles.add(b);
            }
        }
        if (brands.isEmpty()) w.add("缺少品牌头部模块，邮件顶部无品牌标识");
        if (footers.isEmpty()) w.add("缺少页脚模块，合规信息可能缺失");
        if (brands.size() > 1) w.add("存在多个品牌头部模块，仅渲染第一个");
        if (footers.size() > 1) w.add("存在多个页脚模块，仅渲染最后一个");

        List<MailBlock> out = new ArrayList<>();
        brands.stream().min(Comparator.comparingInt(MailBlock::getOrder)).ifPresent(out::add);
        middles.sort(Comparator.comparingInt(MailBlock::getOrder));
        out.addAll(middles);
        footers.stream().max(Comparator.comparingInt(MailBlock::getOrder)).ifPresent(out::add);
        return out;
    }

    // ---------- 各类模块 ----------

    private void renderBrand(Element td, Blocks.Brand b, List<String> w) {
        td.attr("style", "padding:28px 32px 20px 32px;border-bottom:1px solid #3a1c47;");
        if (notBlank(b.brandName))
            div(td, "font-size:13px;letter-spacing:2px;color:#e12ce0;font-weight:700;margin-bottom:12px;", b.brandName);
        if (notBlank(b.title))
            div(td, "font-size:26px;line-height:1.3;color:#ffffff;font-weight:700;font-family:Georgia,serif;", b.title);
        else w.add("品牌头部缺少主标题");
        if (notBlank(b.subtitle))
            div(td, "font-size:13px;color:#b98fd0;margin-top:8px;", b.subtitle);
    }

    private void renderText(Element td, Blocks.Text b, List<String> w) {
        td.attr("style", "padding:10px 32px;");
        if (notBlank(b.content)) {
            div(td, "margin:0 0 12px 0;font-size:" + clamp(b.fontSize, 12, 24) + "px;line-height:1.7;"
                    + "color:#e8dff0;text-align:" + align(b.align) + ";", b.content);
        }
        ctaButton(td, b.ctaText, b.ctaUrl, w);
    }

    private void renderMedia(Element td, Blocks.Media b, List<String> w) {
        td.attr("style", "padding:12px 32px;");
        boolean dual = "double".equals(b.layout);
        Element row = td.appendElement("table").attr("width", "100%")
                .attr("cellpadding", "0").attr("cellspacing", "0").attr("border", "0");
        Element tr = row.appendElement("tr");

        // 双图用 imageUrl + imageUrl2；单图只用 imageUrl（兼容只填了第二张的情况）
        String[] urls = dual
                ? new String[]{b.imageUrl, b.imageUrl2}
                : new String[]{b.imageUrl != null && !b.imageUrl.isBlank() ? b.imageUrl : b.imageUrl2};

        int slots = dual ? 2 : 1;
        for (int i = 0; i < slots; i++) {
            Element c = tr.appendElement("td")
                    .attr("width", dual ? "50%" : "100%")
                    .attr("align", "center")
                    .attr("style", "padding:" + (dual ? "0 5px" : "0") + ";");

            String src = (i < urls.length) ? safeHref(urls[i], w, "图文模块第 " + (i + 1) + " 张图") : null;
            if (src != null) {
                // 有图片：渲染真实 <img>。邮件客户端对 fixed width/height 支持最好，
                // 同时保留 max-width:100% 防止在小屏溢出。
                c.appendElement("img").attr("src", src)
                        .attr("alt", notBlank(b.altText) ? b.altText : "")
                        .attr("width", "560")
                        .attr("style", "display:block;width:100%;max-width:100%;height:auto;"
                                + "border-radius:8px;border:0;outline:none;text-decoration:none;");
            } else {
                // 没填图片：渲染占位块，并在 warnings 里明确提示（否则运营会以为已经放图了）
                Element ph = c.appendElement("div").attr("style",
                        "width:100%;height:150px;background:linear-gradient(135deg,#3a1c47,#5a2a6e);"
                        + "border-radius:8px;line-height:150px;color:#8b6fa0;font-size:12px;text-align:center;");
                ph.text("未选择图片");
                if (notBlank(urls[i])) {
                    w.add("图文模块第 " + (i + 1) + " 张图的地址不可用（仅支持 http/https 或上传后的站内地址），已改为占位");
                } else {
                    w.add("图文模块第 " + (i + 1) + " 张图尚未选择图片，邮件里会显示占位块");
                }
            }
            if (dual && i == 0) {
                // VS 徽章只在左右双图布局展示（PRD 4.2.3 D）
                c.appendElement("div").attr("style",
                        "margin-top:6px;color:#e12ce0;font-size:11px;font-weight:700;letter-spacing:1px;")
                        .text(notBlank(b.badge) ? b.badge : "VS");
            }
        }
        if (notBlank(b.caption))
            div(td, "font-size:12.5px;color:#b98fd0;margin-top:10px;text-align:center;", b.caption);
        ctaButton(td, b.btnText, b.link, w);
    }

    private void renderArticle(Element td, Blocks.Article b, List<String> w) {
        td.attr("style", "padding:16px 32px;");
        if (notBlank(b.eyebrow))
            div(td, "font-size:11.5px;letter-spacing:1.5px;color:#e12ce0;font-weight:600;"
                    + "text-transform:uppercase;margin-bottom:8px;", b.eyebrow);
        if (notBlank(b.headline))
            div(td, "font-size:22px;line-height:1.35;color:#fff;font-family:Georgia,serif;"
                    + "font-weight:700;margin-bottom:10px;", b.headline);
        if (notBlank(b.lead))
            div(td, "font-size:14px;line-height:1.7;color:#c9b5d6;font-style:italic;"
                    + "border-left:2px solid #8b2fd6;padding-left:12px;margin-bottom:12px;", b.lead);
        if (notBlank(b.body))
            div(td, "font-size:14px;line-height:1.8;color:#e8dff0;", b.body);
        ctaButton(td, b.ctaText, b.ctaUrl, w);
    }

    private void renderPromo(Element td, Blocks.Promo b, List<String> w) {
        td.attr("style", "padding:16px 32px;");
        if (notBlank(b.title))
            div(td, "font-size:15px;font-weight:600;color:#fff;margin-bottom:10px;", b.title);

        if (b.links != null) {
            for (Blocks.Promo.Link l : b.links) {
                if (l == null || !notBlank(l.text)) continue;   // 空文案不渲染
                if (!notBlank(l.url)) { w.add("导流按钮「" + l.text + "」缺少链接，未渲染"); continue; }
                String href = safeHref(l.url, w, "导流按钮「" + l.text + "」");
                if (href == null) continue;                     // 协议不在白名单，已写告警并丢弃
                Element a = td.appendElement("a")
                        .attr("href", href)
                        .attr("style", "display:block;padding:11px 16px;margin-bottom:8px;background:#341a42;"
                                + "border:1px solid #5a2a6e;border-radius:6px;color:#f0d9ff;"
                                + "text-decoration:none;font-size:13.5px;");
                a.text(l.text);
            }
        }
        // 高级优惠按钮：留空不显示（PRD 4.2.3 E）
        if (notBlank(b.highlightText) && notBlank(b.highlightUrl)) {
            String href = safeHref(b.highlightUrl, w, "高级优惠按钮「" + b.highlightText + "」");
            if (href != null) {
                Element a = td.appendElement("a")
                        .attr("href", href)
                        .attr("style", "display:block;text-align:center;padding:13px 20px;margin-top:6px;"
                                + "background:#e12ce0;border-radius:6px;color:#fff;font-weight:700;"
                                + "text-decoration:none;font-size:14.5px;");
                a.text(b.highlightText);
            }
        } else if (notBlank(b.highlightText)) {
            w.add("高级优惠按钮缺少链接，未渲染");
        }
    }

    private void renderCommunity(Element td, Blocks.Community b, List<String> w) {
        td.attr("style", "padding:16px 32px;text-align:center;");
        if (notBlank(b.lead))
            div(td, "font-size:13px;color:#b98fd0;margin-bottom:10px;", b.lead);
        if (notBlank(b.name)) {
            String href = notBlank(b.url) ? safeHref(b.url, w, "社群入口「" + b.name + "」") : null;
            if (href != null) {
                Element a = td.appendElement("a").attr("href", href)
                        .attr("style", "display:inline-block;padding:11px 26px;background:#8b2fd6;"
                                + "border-radius:20px;color:#fff;text-decoration:none;font-size:13.5px;font-weight:600;");
                a.text(b.name);
            } else {
                if (!notBlank(b.url)) w.add("社群入口缺少链接，未渲染按钮");
                div(td, "font-size:13px;color:#c9b5d6;", b.name);
            }
        }
    }

    private void renderFooter(Element td, Blocks.Footer b, List<String> w) {
        td.attr("style", "padding:24px 32px 28px 32px;border-top:1px solid #3a1c47;");
        if (!notBlank(b.copyright)) w.add("页脚缺少版权文案（合规要求）");
        else div(td, "font-size:12px;color:#8b7a99;line-height:1.8;", b.copyright);

        if (!notBlank(b.unsubscribeText)) {
            w.add("页脚缺少退订说明（合规要求）");
        } else {
            Element d = td.appendElement("div").attr("style", "font-size:12px;color:#8b7a99;margin-top:6px;");
            d.appendElement("a")
                    .attr("href", "${unsubscribeUrl}")   // 逐用户发送时替换，不在渲染阶段固化
                    .attr("style", "color:#b98fd0;text-decoration:underline;")
                    .text(b.unsubscribeText);
        }
        if (notBlank(b.privacyUrl)) {
            String href = safeHref(b.privacyUrl, w, "隐私协议链接");
            if (href != null) {
                Element d = td.appendElement("div").attr("style", "font-size:12px;color:#8b7a99;margin-top:4px;");
                d.appendElement("a").attr("href", href)
                        .attr("style", "color:#b98fd0;text-decoration:underline;").text("隐私协议");
            }
        } else w.add("页脚缺少隐私协议入口（合规要求）");
    }

    // ---------- 工具 ----------

    /**
     * href/src 协议白名单（评审 B-3，安全红线）。
     *
     * 邮件正文最终进邮件客户端与后台预览（同源 srcdoc iframe）渲染，用户可编辑的
     * 链接字段必须在这里就拦住 `javascript:` / `data:` / `vbscript:` / `file:` 等。
     * 前端沙箱是第二道防线，**不能替代本层**。
     *
     * 放行：http / https / mailto / tel，以及站内相对路径（以 / 开头或以 # 开头的锚点）。
     * 其它一律返回 null（调用方不渲染该按钮）并写一条 warnings。
     */
    static String safeHref(String raw, List<String> warnings, String where) {
        if (raw == null) return null;
        String v = raw.trim();
        if (v.isEmpty()) return null;
        // 站内相对路径 / 锚点：不含 scheme，安全
        if (v.startsWith("/") || v.startsWith("#")) return v;
        // 取 scheme（RFC3986: ALPHA *( ALPHA / DIGIT / "+" / "-" / "." ) ":"）
        int colon = v.indexOf(':');
        if (colon <= 0) return null;                       // 无 scheme 也不以 / # 开头 → 丢弃（如 "example.com"）
        String scheme = v.substring(0, colon).toLowerCase(java.util.Locale.ROOT);
        // 归一：去掉浏览器会忽略的控制字符/空白再判 scheme，防 "java\tscript:"
        StringBuilder cleaned = new StringBuilder();
        for (char c : scheme.toCharArray()) {
            if (c <= 0x20 || c == 0x7f) continue;
            cleaned.append(c);
        }
        scheme = cleaned.toString();
        boolean ok = switch (scheme) {
            case "http", "https", "mailto", "tel" -> true;
            default -> false;
        };
        if (!ok) {
            warnings.add(where + "的链接协议不在白名单（仅允许 http/https/mailto/tel），已丢弃：" + abbrev(raw));
            return null;
        }
        // 通过白名单后仍要剔除可执行 scheme 的前置空白/控制字符，避免 " javascript:" 之类绕过
        return v;
    }

    private static String abbrev(String s) {
        String t = s.trim();
        if (t.length() <= 60) return t;
        return t.substring(0, 60) + "...";
    }

    private void ctaButton(Element td, String text, String url, List<String> w) {
        if (!notBlank(text)) return;
        if (!notBlank(url)) { w.add("按钮「" + text + "」缺少跳转链接，按钮未渲染"); return; }
        String href = safeHref(url, w, "按钮「" + text + "」");
        if (href == null) return;
        Element wrap = td.appendElement("div").attr("style", "margin:10px 0 6px 0;");
        wrap.appendElement("a").attr("href", href)
                .attr("style", "display:inline-block;padding:12px 28px;background:#e12ce0;color:#fff;"
                        + "text-decoration:none;border-radius:6px;font-weight:600;font-size:14px;")
                .text(text);
    }

    private void div(Element td, String style, String text) {
        td.appendElement("div").attr("style", style).text(text);   // text() 自动转义
    }

    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }

    private static String align(String a) {
        return switch (a == null ? "" : a) {
            case "center" -> "center";
            case "right" -> "right";
            default -> "left";
        };
    }

    private static int clamp(Integer v, int lo, int hi) {
        if (v == null) return lo;
        return Math.max(lo, Math.min(hi, v));
    }
}