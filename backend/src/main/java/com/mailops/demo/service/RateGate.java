package com.mailops.demo.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

/**
 * 全局限速门：单行预约式 pacing（架构方案 4.3，**不是令牌桶**）。
 *
 * 原理：mail_rate_gate 里一个批次一行，只有 next_at <= now() 才放行；
 * 放行后把 next_at 往后推 3600/rate 秒。多 Worker 竞争同一行，
 * UPDATE 的行锁天然串行化，因此**全局严格匀速、无初始突发**。
 *
 * 为什么不用令牌桶：架构方案附录 C 实测，10000 封/小时下令牌桶 3 秒放行 29 封
 * （理论 8.3），违反 M3-AC1「无单分钟超 17 封」；预约式实测 0.41 秒/封匀速。
 */
@Service
public class RateGate {

    private static final Logger log = LoggerFactory.getLogger(RateGate.class);

    private final JdbcTemplate jdbc;

    public RateGate(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 给批次创建/重置限速门。已存在则只更新速率，不动 next_at（避免打乱正在进行节奏）。 */
    public void ensureGate(long batchId, int ratePerHour) {
        int rate = clampRate(ratePerHour);
        int updated = jdbc.update(
            "UPDATE mail_rate_gate SET rate_per_hour = ?, updated_at = now() WHERE batch_id = ?",
            rate, batchId);
        if (updated == 0) {
            jdbc.update(
                "INSERT INTO mail_rate_gate (batch_id, rate_per_hour, next_at, updated_at) " +
                "VALUES (?, ?, now(), now()) ON CONFLICT (batch_id) DO NOTHING",
                batchId, rate);
        }
    }

    /** 改速率，即时生效（M3-AC3：60 秒内）——下一轮预约即按新值推进，不重启、不重置批次 */
    public void updateRate(long batchId, int ratePerHour) {
        jdbc.update("UPDATE mail_rate_gate SET rate_per_hour = ?, updated_at = now() WHERE batch_id = ?",
                clampRate(ratePerHour), batchId);
    }

    /**
     * 尝试取一个发送许可。
     *
     * @return true 表示拿到许可，可以发一封；false 表示还没到时间，调用方应按 {@link #waitMillis} 等待
     */
    public boolean tryAcquire(long batchId) {
        List<Timestamp> rows = jdbc.query(
            "UPDATE mail_rate_gate " +
            "   SET next_at = GREATEST(next_at, now()) + (interval '1 second' * (3600.0 / rate_per_hour)), " +
            "       updated_at = now() " +
            " WHERE batch_id = ? AND next_at <= now() " +
            "RETURNING next_at",
            (rs, i) -> rs.getTimestamp(1), batchId);
        return !rows.isEmpty();
    }

    /**
     * 距离下一次可发送还有多少毫秒（用于阻塞等待，不用 Thread.sleep 死循环空转）。
     * 上限 2 秒，避免速率配置错误导致长时间不响应暂停。
     */
    public long waitMillis(long batchId) {
        try {
            Timestamp next = jdbc.queryForObject(
                "SELECT next_at FROM mail_rate_gate WHERE batch_id = ?", Timestamp.class, batchId);
            if (next == null) return 200;
            long ms = next.toInstant().toEpochMilli() - Instant.now().toEpochMilli();
            return Math.max(10, Math.min(2000, ms));
        } catch (Exception e) {
            return 200;
        }
    }

    /** 读当前速率与下一次放行时间，供详情页展示 */
    public RateState state(long batchId) {
        List<RateState> rows = jdbc.query(
            "SELECT rate_per_hour, next_at FROM mail_rate_gate WHERE batch_id = ?",
            (rs, i) -> new RateState(rs.getInt(1), rs.getTimestamp(2) == null ? null : rs.getTimestamp(2).toInstant()),
            batchId);
        return rows.isEmpty() ? new RateState(0, null) : rows.get(0);
    }

    /** 速率上限保护：1..1000000（配置错误时不至于把 next_at 推成天文数字或 0） */
    static int clampRate(int rate) {
        if (rate < 1) return 1;
        return Math.min(rate, 1_000_000);
    }

    /**
     * 纯算法：预约式 pacing 在给定窗口内最多放行多少封。
     * 供单元测试与 verify.sh 断言用（1000 封/时 → 60 分钟最多 60 封；
     * 注意这里算的是上限 3600/gap，与令牌桶的"桶容量"语义完全不同）。
     */
    public static int maxInWindow(int ratePerHour, int windowSeconds) {
        int rate = clampRate(ratePerHour);
        double gap = 3600.0 / rate;
        return (int) Math.floor(windowSeconds / gap);
    }

    public record RateState(int ratePerHour, Instant nextAt) {}
}