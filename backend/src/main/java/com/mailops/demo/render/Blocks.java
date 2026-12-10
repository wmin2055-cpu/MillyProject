package com.mailops.demo.render;

/** 7 类内容模块的 POJO。字段名与前端 blocks JSON 一一对应。 */
public class Blocks {

    public static class Base {
        public String type;
        public String id;
        public boolean on = true;
        public int order = 0;

        public String getType() { return type; }
        public String getId() { return id; }
        public boolean isOn() { return on; }
        public int getOrder() { return order; }
    }

    public static class Brand extends Base implements MailRendererImpl.MailBlock {
        public String brandName;
        public String title;
        public String subtitle;
    }

    public static class Text extends Base implements MailRendererImpl.MailBlock {
        public String content;
        public String align = "left";
        public Integer fontSize = 15;
        public String ctaText;
        public String ctaUrl;
    }

    public static class Media extends Base implements MailRendererImpl.MailBlock {
        public String layout = "single";   // single / double
        public String caption;
        public String link;
        public String btnText;
        public String badge = "VS";
        /** 单图布局的图片地址（上传后返回的 /api/assets/xxx 或外部 http(s) 地址） */
        public String imageUrl;
        /** 双图布局的左图地址 */
        public String imageUrl2;
        /** 图片说明（图片未加载时显示） */
        public String altText;
    }

    public static class Article extends Base implements MailRendererImpl.MailBlock {
        public String eyebrow;
        public String headline;
        public String lead;
        public String body;
        public String ctaText;
        public String ctaUrl;
    }

    public static class Promo extends Base implements MailRendererImpl.MailBlock {
        public String title;
        public java.util.List<Link> links;
        public String highlightText;
        public String highlightUrl;

        public static class Link {
            public String text;
            public String url;
        }
    }

    public static class Community extends Base implements MailRendererImpl.MailBlock {
        public String lead;
        public String name;
        public String url;
    }

    public static class Footer extends Base implements MailRendererImpl.MailBlock {
        public String copyright;
        public String unsubscribeText;
        public String privacyUrl;
    }
}