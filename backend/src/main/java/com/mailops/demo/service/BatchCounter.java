package com.mailops.demo.service;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 批次计数器批量刷新技术（架构方案 6.3 + 附录 B 第 5 条）。
 *
 * 为什么不能逐封 UPDATE：20 万封 = 20 万次写，IO 打满；实测读计数器 0-1ms，
 * 每 10 封或每 2 秒批量刷一次，终结时以明细聚合值校正一次。
 *
 * 并发安全：同一批次的计数增量在 Worker 内累积，用 CAS 取增量后再 UPDATE，
 * 两个 Worker 同时刷也只是两次独立累加（都是 +delta），不会互相覆盖。
 */
@Service
public class BatchCounter {

    private final JdbcTemplate jdbc;

    public BatchCounter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public static class Pending {
        private final AtomicInteger ok = new AtomicInteger();
        private final AtomicInteger fail = new AtomicInteger();
        private final AtomicInteger bounce = new AtomicInteger();
        private final AtomicInteger complaint = new AtomicInteger();
        private volatile long lastFlushMs = System.currentTimeMillis();
        private volatile boolean dirty = false;

        public void incOk() { ok.incrementAndGet(); dirty = true; }
        public void incFail() { fail.incrementAndGet(); dirty = true; }
        public void incBounce() { bounce.incrementAndGet(); dirty = true; }
        public void incComplaint() { complaint.incrementAndGet(); dirty = true; }

        public boolean shouldFlush(int every, long maxMillis) {
            int n = ok.get() + fail.get() + bounce.get() + complaint.get();
            return dirty && (n >= every || System.currentTimeMillis() - lastFlushMs >= maxMillis);
        }

        public Snapshot drain() {
            int o = ok.getAndSet(0);
            int f = fail.getAndSet(0);
            int b = bounce.getAndSet(0);
            int c = complaint.getAndSet(0);
            lastFlushMs = System.currentTimeMillis();
            dirty = false;
            return new Snapshot(o, f, b, c);
        }

        public boolean hasPending() {
            return ok.get() + fail.get() + bounce.get() + complaint.get() > 0;
        }
    }

    public record Snapshot(int ok, int fail, int bounce, int complaint) {
        public boolean empty() { return ok == 0 && fail == 0 && bounce == 0 && complaint == 0; }
    }

    /** 原子累加增量到 mail_batch 计数器（不读-改-写业务字段，避免覆盖） */
    public void apply(long batchId, Snapshot s) {
        if (s.empty()) return;
        jdbc.update(
            "UPDATE mail_batch SET ok_cnt = ok_cnt + ?, fail_cnt = fail_cnt + ?, " +
            "       bounce_cnt = bounce_cnt + ?, complaint_cnt = complaint_cnt + ? " +
            " WHERE id = ?",
            s.ok(), s.fail(), s.bounce(), s.complaint(), batchId);
    }

    /**
     * 终结时校正：以明细实际聚合值为准，写回 ok/fail/inflight/bounce，
     * 保证 ok + fail + inflight == total 恒等（M5-AC3）。
     */
    public void reconcile(long batchId, RecipientWriter.Aggregate agg, boolean finished) {
        jdbc.update(
            "UPDATE mail_batch SET total = ?, ok_cnt = ?, fail_cnt = ?, " +
            "       inflight_cnt = ?, bounce_cnt = ?, " +
            "       status = CASE WHEN ? THEN " +
            "           CASE WHEN ? > 0 THEN 'partial' ELSE 'sent' END " +
            "       ELSE status END, " +
            "       finished_at = CASE WHEN ? THEN now() ELSE finished_at END " +
            " WHERE id = ?",
            agg.total(), agg.ok(), agg.fail(), agg.inflight(), agg.bounce(),
            finished, agg.fail(), finished, batchId);
    }

    /** 只刷在途数（不终结时用，让详情页 inflight 有值） */
    public void updateInflight(long batchId, long inflight) {
        jdbc.update("UPDATE mail_batch SET inflight_cnt = ? WHERE id = ?", inflight, batchId);
    }
}
