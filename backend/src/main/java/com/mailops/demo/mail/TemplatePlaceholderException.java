package com.mailops.demo.mail;

/** 占位符替换不完整 / 退订链接缺失，属于不可重试的发送前失败。 */
public class TemplatePlaceholderException extends RuntimeException {
    public TemplatePlaceholderException(String message) {
        super(message);
    }
}