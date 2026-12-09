package com.mailops.demo.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * 演示数据源开关（M2-AC7 的**唯一判定点**）。
 *
 * 口径：**fail-closed**。只有显式配置 `mail.allow-demo-source=true`
 * （或环境变量 `MAIL_ALLOW_DEMO_SOURCE=true`、命令行 `--mail.allow-demo-source=true`）才允许
 * 使用演示表 {@code demo_users} 当真实收件人来源；任何其它取值（含未配置、空串、拼写错误）
 * 一律视为**禁止**。
 *
 * 为什么必须 fail-closed：运维把同一个 jar 部署到生产、什么都不设，若默认 true，
 * 系统会把 7 条演示用户当成真实用户发出去且不报错（需求 R-09 要防的事故）。
 * 默认 false 时，未配置 = 拒绝，故障表现是"提交被拒 + 明确错误信息"，而不是"静默发错人"。
 *
 * 配置来源统一走 Spring {@link Environment}，因此
 * application.properties / 环境变量 / JVM 系统属性 / 命令行参数 四种方式都生效，
 * 不再混用 {@code System.getProperty} 与 {@code System.getenv}（那两种读不到
 * application.properties 与 {@code --mail.allow-demo-source=} 命令行参数，
 * 曾导致"改配置没生效"）。
 */
@Component
public class DemoSourcePolicy {

    private static final Logger log = LoggerFactory.getLogger(DemoSourcePolicy.class);

    /** 配置键。生产 application.properties 必须显式写 false（默认值也是 false，写出来是为了让人看见） */
    public static final String PROPERTY = "mail.allow-demo-source";

    /** 演示表名：当前唯一的数据源实现。换用户中心后这里与新实现一起替换 */
    public static final String DEMO_TABLE = "demo_users";

    private final String rawValue;
    private final boolean allowed;

    @org.springframework.beans.factory.annotation.Autowired
    public DemoSourcePolicy(Environment env) {
        this.rawValue = env.getProperty(PROPERTY);
        this.allowed = parse(rawValue);
        if (allowed) {
            log.warn("演示数据源已显式开启（{}={}）：收件人来源为演示表 {}。"
                    + "仅限演示/测试环境，生产禁止（M2-AC7）", PROPERTY, rawValue, DEMO_TABLE);
        } else {
            log.info("演示数据源未开启（{}={}，默认关闭）：使用演示表 {} 的接口将返回 422。"
                    + "演示/测试环境请显式设 MAIL_ALLOW_DEMO_SOURCE=true",
                    PROPERTY, rawValue, DEMO_TABLE);
        }
    }

    /** 单元测试用（不依赖 Spring 环境） */
    DemoSourcePolicy(String rawValue) {
        this.rawValue = rawValue;
        this.allowed = parse(rawValue);
    }

    /**
     * 严格解析：只有忽略大小写与首尾空白的 "true" 才算开启。
     * null / "" / "false" / "yes" / "1" 一律 false（fail-closed，不给模糊值留后门）。
     */
    static boolean parse(String raw) {
        if (raw == null) return false;
        return "true".equalsIgnoreCase(raw.trim());
    }

    public boolean allowed() {
        return allowed;
    }

    /** 原始配置值，供 /api/health 展示（未配置时为 null） */
    public String rawValue() {
        return rawValue;
    }

    /**
     * 断言允许使用演示数据源，否则抛 422 并给出可执行的修复指引。
     *
     * @param operation 触发点描述，便于日志与前端提示定位（如"提交群发"）
     */
    public void assertAllowed(String operation) {
        if (allowed) return;
        throw ApiException.invalid(java.util.List.of(
                operation + "被拒绝：收件人数据源为演示表 " + DEMO_TABLE
                + "，而本环境未显式开启演示数据源（" + PROPERTY
                + " / 环境变量 MAIL_ALLOW_DEMO_SOURCE，默认 false，M2-AC7）。"
                + "生产环境请配置用户中心只读库；演示/测试环境请显式设 "
                + "MAIL_ALLOW_DEMO_SOURCE=true 后重启"));
    }
}
