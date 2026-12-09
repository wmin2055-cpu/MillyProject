package com.mailops.demo.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 队列存储：mail_recipient 表即队列（架构方案 4.2）。
 *
 * 领取 SQL 的两条铁律：
 * 1. FOR UPDATE SKIP LOCKED —— 多 Worker 各拿不重叠的行，不会重复投递（M6-AC2）
 * 2. lease_until 租约 —— 进程被 kill 时行卡在 sending 的恢复机制（线上 A-7 成因修复）
 *
 * 领取时同时按 next_attempt_at 过滤（重试退避，架构方案 4.6）。
 */
@Service
public class MailQueue {

    private final JdbcTemplate jdbc;

    public MailQueue(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * 领取某批次待发送明细。返回领取到的行（已置 sending + attempts+1 + 租约）。
     *
     * @param limit 本次最多领取多少条
     */
    public List<Claimed> claim(long batchId, int limit, int leaseSeconds) {
        // PG 不允许在 UPDATE 的子查询里写 FOR UPDATE，只能用 CTE 先锁行再更新
        return jdbc.query(
            "WITH picked AS (" +
            "   SELECT id, created_month FROM mail_recipient" +
            "    WHERE batch_id = ? AND status = 'pending'" +
            "      AND (next_attempt_at IS NULL OR next_attempt_at <= now())" +
            "    ORDER BY id" +
            "    LIMIT ?" +
            "    FOR UPDATE SKIP LOCKED" +
            ") " +
            "UPDATE mail_recipient r " +
            "   SET status = 'sending', attempts = attempts + 1, " +
            "       lease_until = now() + (? || ' seconds')::interval " +
            "  FROM picked p " +
            " WHERE r.id = p.id AND r.created_month = p.created_month " +
            "RETURNING r.id, r.created_month, r.user_id, r.email",
            (rs, i) -> new Claimed(
                    rs.getLong("id"),
                    rs.getDate("created_month").toLocalDate(),
                    rs.getLong("user_id"),
                    rs.getString("email")),
            batchId, limit, leaseSeconds);
    }

    /**
     * 租约回收：崩溃瞬间在途的行（sending 且租约过期）回退为 pending。
     * Worker 启动时调用一次，已 sent 的行不会被选中（WHERE status='sending'）。
     */
    public int recoverLeases() {
        return jdbc.update(
            "UPDATE mail_recipient SET status = 'pending', lease_until = NULL " +
            "WHERE status = 'sending' AND lease_until < now()");
    }

    /** 某批次还有多少条 pending（含退避中的） */
    public long countPending(long batchId) {
        return jdbc.queryForObject(
            "SELECT count(*) FROM mail_recipient WHERE batch_id = ? AND status = 'pending'",
            Long.class, batchId);
    }

    /** 某批次当前有多少条 in-flight（sending 租约中），供批次终结判定 */
    public long countInflight(long batchId) {
        return jdbc.queryForObject(
            "SELECT count(*) FROM mail_recipient WHERE batch_id = ? AND status IN ('sending')",
            Long.class, batchId);
    }

    /** 死信视图：重试耗尽仍失败的行（status='dead'，等待人工重试，不自动清理） */
    public List<MapRow> listDead(long batchId, int limit) {
        return jdbc.query(
            "SELECT id, email, attempts, error_code, error_msg, sent_at " +
            "FROM mail_recipient WHERE batch_id = ? AND status = 'dead' ORDER BY id LIMIT ?",
            (rs, i) -> new MapRow(rs.getLong("id"), rs.getString("email"), rs.getInt("attempts"),
                    rs.getString("error_code"), rs.getString("error_msg")),
            batchId, limit);
    }

    public record Claimed(long id, java.time.LocalDate createdMonth, long userId, String email) {}

    public record MapRow(long id, String email, int attempts, String errorCode, String errorMsg) {}
}
