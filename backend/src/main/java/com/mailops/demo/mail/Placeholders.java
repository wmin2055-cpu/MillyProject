package com.mailops.demo.mail;

import java.util.regex.Pattern;

/** 占位符替换与残留校验（架构方案 3.3）。 */
public final class Placeholders {

    /** 实发报文中出现 ${ 即视为替换不完整，拒绝投递（M4-AC3）。 */
    private static final Pattern RESIDUAL = Pattern.compile("\\$\\{");

    private Placeholders() {}

    /** 替换后仍有 ${ 残留则抛异常，调用方不得继续投递。 */
    public static void assertNoResidual(String html, String to) {
        if (html != null && RESIDUAL.matcher(html).find()) {
            throw new TemplatePlaceholderException(
                "邮件正文存在未替换的 ${ 占位符，拒绝投递（收件人 " + Mask.email(to) + "）");
        }
    }

    public static boolean hasResidual(String html) {
        return html != null && RESIDUAL.matcher(html).find();
    }

    /** 退订链接必须存在（合规硬要求），缺失即发送失败。 */
    public static void assertUnsubscribePresent(String html) {
        if (html == null || !html.contains("unsubscribe")) {
            throw new TemplatePlaceholderException("邮件正文缺少退订链接，拒绝投递");
        }
    }
}