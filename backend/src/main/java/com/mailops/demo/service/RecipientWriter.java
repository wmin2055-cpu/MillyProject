package com.mailops.demo.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

/**
 * 状态回写（架构方案 阶段⑥⑦ + 4.6 失败重试）。
 *
 * 三条纪律：
 * 1. 回写带条件 {@code WHERE id=? AND status='sending'}，避免覆盖已被租约回收/人工重置的行
 * 2. 计数器**不逐封 UPDATE**，由 {@link BatchCounter} 批量刷（20 万次写会打满 IO）
 * 3. 终态判定以明细实际聚合为准做一次校正，保证 ok+fail+inflight == total
 */
@Service
public class RecipientWriter {

    private final JdbcTemplate jdbc;

    public RecipientWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 成功：置 sent + provider_msg_id + sent_at */
    public int markSent(long id, String provider, String providerMsgId) {
        return jdbc.update(
            "UPDATE mail_recipient SET status = 'sent', provider = ?, provider_msg_id = ?, " +
            "       sent_at = now(), lease_until = NULL, next_attempt_at = NULL, " +
            "       error_code = NULL, error_msg = NULL " +
            " WHERE id = ? AND status = 'sending'",
            provider, providerMsgId, id);
    }

    /**
     * 可重试失败：回 pending + 退避（1/5/15 分钟，第 3 次重试用尽后转 dead）。
     *
     * @param attempts      本次已尝试次数（领取时已 +1）
     * @param maxAttempts   最大尝试次数
     */
    public Outcome markRetryable(long id, String errorCode, String errorMsg,
                                 int attempts, int maxAttempts) {
        if (attempts >= maxAttempts) {
            jdbc.update(
                "UPDATE mail_recipient SET status = 'dead', error_code = ?, error_msg = ?, " +
                "       lease_until = NULL WHERE id = ? AND status = 'sending'",
                errorCode, errorMsg, id);
            return Outcome.DEAD;
        }
        int backoffMinutes = backoffMinutes(attempts);
        jdbc.update(
            "UPDATE mail_recipient SET status = 'pending', error_code = ?, error_msg = ?, " +
            "       lease_until = NULL, " +
            "       next_attempt_at = now() + (? || ' minutes')::interval " +
            " WHERE id = ? AND status = 'sending'",
            errorCode, errorMsg, backoffMinutes, id);
        return Outcome.RETRY_SCHEDULED;
    }

    /** 不可重试失败：直接 failed，不重试 */
    public int markFailed(long id, String errorCode, String errorMsg) {
        return jdbc.update(
            "UPDATE mail_recipient SET status = 'failed', error_code = ?, error_msg = ?, " +
            "       lease_until = NULL, next_attempt_at = NULL " +
            " WHERE id = ? AND status = 'sending'",
            errorCode, errorMsg, id);
    }

    /**
     * 退避间隔：attempts=1 → 1 分钟，2 → 5 分钟，3 → 15 分钟（M5-AC1）。
     * 第 4 次失败（attempts=4）不再重试，直接进死信。
     */
    static int backoffMinutes(int attempts) {
        return switch (attempts) {
            case 1 -> 1;
            case 2 -> 5;
            default -> 15;
        };
    }

    /** 投递幂等占位：同一明细的 send 操作只记一行（M6-AC2 投递层）。 */
    public boolean claimSendOp(long recipientId) {
        int n = jdbc.update(
            "INSERT INTO mail_recipient_op (recipient_id, op) VALUES (?, 'send') " +
            "ON CONFLICT (recipient_id, op) DO NOTHING", recipientId);
        return n > 0;
    }

    /** 释放幂等占位（本次投递确认失败且需要重试时调用），保证重试仍能投递 */
    public void releaseSendOp(long recipientId) {
        jdbc.update("DELETE FROM mail_recipient_op WHERE recipient_id = ? AND op = 'send'", recipientId);
    }

    /**
     * 人工重试：仅重置 failed / dead 行，已 sent 的行不受影响（M5-AC4）。
     *
     * 关键：必须**同时清掉幂等占位**（mail_recipient_op）。
     * 否则 Worker 领到行后会因占位仍在而判 DUPLICATE_SUPPRESSED，
     * 重试永远发不出去——这是 A-2 类"重试无效"缺陷的根因。
     */
    public int retryFailed(long batchId) {
        // 先清占位（只清失败行的，已 sent 行的占位保留，防止重复投递）
        jdbc.update(
            "DELETE FROM mail_recipient_op WHERE recipient_id IN (" +
            "  SELECT id FROM mail_recipient WHERE batch_id = ? AND status IN ('failed','dead'))",
            batchId);
        return jdbc.update(
            "UPDATE mail_recipient SET status = 'pending', attempts = 0, lease_until = NULL, " +
            "       next_attempt_at = NULL, error_code = NULL, error_msg = NULL " +
            " WHERE batch_id = ? AND status IN ('failed', 'dead')", batchId);
    }

    /** 服务商回执更新：delivered → sent、硬退信 → bounced、投诉 → complained */
    public int applyProviderEvent(long recipientId, String eventType, String reason) {
        if (recipientId <= 0) return 0;
        return switch (eventType) {
            case "delivered" -> jdbc.update(
                "UPDATE mail_recipient SET status = 'sent', sent_at = COALESCE(sent_at, now()) " +
                " WHERE id = ? AND status IN ('sent','sending')", recipientId);
            case "bounce" -> jdbc.update(
                "UPDATE mail_recipient SET status = 'bounced', bounce_code = ?, bounce_msg = ? " +
                " WHERE id = ? AND status <> 'bounced'", reason, reason, recipientId);
            case "complaint" -> jdbc.update(
                "UPDATE mail_recipient SET status = 'complained' " +
                " WHERE id = ? AND status <> 'complained'", recipientId);
            default -> 0;
        };
    }

    /**
     * 汇总某批次的明细聚合值（终态校正用）。
     * 只在终结时执行一次，不在轮询路径上（架构方案 6.3：轮询读计数器，0-1ms）。
     */
    public Aggregate aggregate(long batchId) {
        List<Aggregate> rows = jdbc.query(
            "SELECT " +
            "  count(*) FILTER (WHERE status = 'sent') AS ok, " +
            "  count(*) FILTER (WHERE status IN ('failed','dead')) AS fail, " +
            "  count(*) FILTER (WHERE status IN ('bounced','complained')) AS bounce, " +
            "  count(*) FILTER (WHERE status = 'sending') AS inflight, " +
            "  count(*) FILTER (WHERE status = 'pending') AS pending, " +
            "  count(*) AS total " +
            "FROM mail_recipient WHERE batch_id = ?",
            (rs, i) -> new Aggregate(rs.getLong("ok"), rs.getLong("fail"), rs.getLong("bounce"),
                    rs.getLong("inflight"), rs.getLong("pending"), rs.getLong("total")),
            batchId);
        return rows.isEmpty() ? new Aggregate(0, 0, 0, 0, 0, 0) : rows.get(0);
    }

    /** 分片级汇总（mail_batch_slice 的计数由 Worker 刷） */
    public void refreshSlices(long batchId) {
        jdbc.update(
            "UPDATE mail_batch_slice s SET " +
            "  total = sub.total, ok_cnt = sub.ok, fail_cnt = sub.fail, " +
            "  status = CASE WHEN sub.inflight = 0 AND sub.pending = 0 THEN 'done' ELSE s.status END, " +
            "  finished_at = CASE WHEN sub.inflight = 0 AND sub.pending = 0 THEN now() ELSE s.finished_at END " +
            "FROM (SELECT slice_id, count(*) AS total, " +
            "             count(*) FILTER (WHERE status='sent') AS ok, " +
            "             count(*) FILTER (WHERE status IN ('failed','dead')) AS fail, " +
            "             count(*) FILTER (WHERE status='sending') AS inflight, " +
            "             count(*) FILTER (WHERE status='pending') AS pending " +
            "      FROM mail_recipient WHERE batch_id = ? AND slice_id IS NOT NULL GROUP BY slice_id) sub " +
            "WHERE s.id = sub.slice_id", batchId);
    }

    public enum Outcome { SENT, RETRY_SCHEDULED, FAILED, DEAD }

    public record Aggregate(long ok, long fail, long bounce, long inflight, long pending, long total) {
        public boolean allTerminal() {
            return inflight == 0 && pending == 0;
        }
    }
}
