package com.mailops.demo.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

/**
 * 演示用户表 {@code demo_users} 的**唯一访问入口**（M2-AC7 覆盖面补强）。
 *
 * 背景：fail-open 缺陷不仅是开关默认值的问题，还有"保护只管集合构建"的问题——
 * 昵称读取、单人搜索、退订写库以前各自拼 SQL 直连 {@code demo_users}，绕开了开关。
 * 现在这些点全部收敛到本类，换客户用户中心只读库时**照本类的方法清单逐个替换**即可，
 * 不用再全仓 grep 表名。
 *
 * 两类gate：
 * - 面向发信/运营的读取（昵称、搜索、单人挑选）：先过 {@link DemoSourcePolicy#assertAllowed}，
 *   未显式开启演示数据源时直接 422，避免在生产把演示用户当真用户用。
 * - 退订闭环（查邮箱、查/写退订标记）：合规路径，**不受开关约束**——
 *   即使用户点了旧邮件里的链接，也不能因为开关关闭就让退订页面报错。
 *   切用户中心时必须把这些方法改成调用用户中心的退订接口（见 docs/design/后端实现说明.md §6.7）。
 */
@Repository
public class DemoUserRepository {

    private final JdbcTemplate jdbc;
    private final DemoSourcePolicy policy;

    public DemoUserRepository(JdbcTemplate jdbc, DemoSourcePolicy policy) {
        this.jdbc = jdbc;
        this.policy = policy;
    }

    // ==================== 面向发信 / 运营的读取（受开关约束） ====================

    /** 逐封替换昵称用；查不到或无权限时返回 null（模板会渲染为空，不阻断投递） */
    public String nickname(long userId) {
        policy.assertAllowed("读取收件人昵称");
        List<String> rows = jdbc.queryForList(
            "SELECT nick FROM " + DemoSourcePolicy.DEMO_TABLE + " WHERE id = ?", String.class, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 单人搜索（P1，/api/users/search）：返回 id/nick/email/credits，含两字词前缀退化策略 */
    public List<Map<String, Object>> search(String kw) {
        policy.assertAllowed("单人搜索");
        // 两字词（含中文）trigram 无法形成三字符窗口，similarity 计分失效，改走前缀匹配
        if (kw != null && kw.length() <= 2) {
            return jdbc.queryForList(
                "SELECT id, nick, email, credits FROM " + DemoSourcePolicy.DEMO_TABLE + " " +
                "WHERE nick ILIKE ? || '%' OR nick ILIKE '%' || ? || '%' " +
                "   OR email ILIKE ? || '%' OR email ILIKE '%' || ? || '%' " +
                "ORDER BY (CASE WHEN nick ILIKE ? || '%' OR email ILIKE ? || '%' THEN 0 ELSE 1 END) " +
                "LIMIT 20",
                kw, kw, kw, kw, kw, kw);
        }
        return jdbc.queryForList(
            "SELECT id, nick, email, credits FROM " + DemoSourcePolicy.DEMO_TABLE + " " +
            "WHERE nick ILIKE '%' || ? || '%' OR email ILIKE '%' || ? || '%' " +
            "ORDER BY similarity(nick, ?) DESC LIMIT 20",
            kw, kw, kw);
    }

    /** 单人挑选（P4，/api/users/pick）：额外带 tier 字段，排除内部账号 */
    public List<Map<String, Object>> pick(String kw) {
        policy.assertAllowed("单人挑选");
        String base = "SELECT id, nick, email, credits, " +
            "CASE WHEN credits>=500 THEN '高积分用户' WHEN credits>=100 THEN '中积分用户' " +
            "WHEN credits>=1 THEN '低积分用户' ELSE '已注册未付费用户' END AS tier " +
            "FROM " + DemoSourcePolicy.DEMO_TABLE + " WHERE ";
        if (kw != null && kw.length() <= 2) {
            return jdbc.queryForList(
                base + "(nick ILIKE ?||'%' OR nick ILIKE '%'||?||'%' " +
                "OR email ILIKE ?||'%' OR email ILIKE '%'||?||'%') " +
                "AND is_internal = false ORDER BY credits DESC LIMIT 20",
                kw, kw, kw, kw);
        }
        return jdbc.queryForList(
            base + "(nick ILIKE '%'||?||'%' OR email ILIKE '%'||?||'%') " +
            "AND is_internal = false ORDER BY similarity(nick,?) DESC, credits DESC LIMIT 20",
            kw, kw, kw);
    }

    // ==================== 退订闭环（合规路径，不受开关约束） ====================

    /**
     * 发送前二次校验（评审 B-6 第二道防线，M7-3）：该用户此刻是否仍可投递。
     *
     * 与 {@link #isUnsubscribed} 的区别：一次查询同时判两件事，且**不受演示数据源开关约束**——
     * 这是合规判断，不是业务读取；开关关闭时也必须能判定"这人不能发"，
     * 否则生产环境反而失去这道防线。用户不存在时返回 false（不发比发错安全）。
     */
    public boolean sendable(long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT unsubscribed, is_internal FROM " + DemoSourcePolicy.DEMO_TABLE + " WHERE id = ?", userId);
        if (rows.isEmpty()) return false;
        Map<String, Object> r = rows.get(0);
        return !Boolean.TRUE.equals(r.get("unsubscribed")) && !Boolean.TRUE.equals(r.get("is_internal"));
    }

    /** 退订页 / 退订提交用：查用户邮箱；不存在返回 null */
    public String emailForUnsubscribe(long userId) {
        List<String> rows = jdbc.queryForList(
            "SELECT email FROM " + DemoSourcePolicy.DEMO_TABLE + " WHERE id = ?", String.class, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    public boolean isUnsubscribed(long userId) {
        Boolean v = jdbc.queryForObject(
            "SELECT unsubscribed FROM " + DemoSourcePolicy.DEMO_TABLE + " WHERE id = ?", Boolean.class, userId);
        return Boolean.TRUE.equals(v);
    }

    /** 置退订标记（真实项目改为调用用户中心退订接口） */
    public void markUnsubscribed(long userId) {
        jdbc.update("UPDATE " + DemoSourcePolicy.DEMO_TABLE + " SET unsubscribed = TRUE WHERE id = ?", userId);
    }
}