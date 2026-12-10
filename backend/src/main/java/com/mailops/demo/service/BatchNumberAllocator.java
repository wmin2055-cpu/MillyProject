package com.mailops.demo.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 批次号分配（评审 B-7，M6-AC3）。
 *
 * 旧实现是 `SELECT MAX(序号)+1` 再 `count(*)` 判重——中间没有锁、没有 ON CONFLICT、
 * 没有重试，注释里写的"ON CONFLICT 重试"压根不存在。20 并发实测 4/20 成功，
 * 16 次撞 mail_batch_batch_no_key 直接 500。
 *
 * 现实现：**计数器表 + 单行原子自增**。
 *   INSERT ... ON CONFLICT (day) DO UPDATE SET last_val = last_val + 1 RETURNING last_val
 * 同一行上的 UPDATE 由 PG 行锁天然串行化，因此并发 N 个提交必得 N 个不同序号，
 * 应用层不做竞争、不需要重试、更不会抛唯一键冲突。
 *
 * 为什么不用 PG sequence：需求要求"每天从 01 重新开始"，sequence 不方便按日重置；
 * 计数器表按 day 做主键天然支持按日归零，且同样原子。
 *
 * 兜底：若计数器表被重置/误删导致算出的号已存在（历史数据），继续自增重取，
 * 最多尝试 100 次；仍然失败则抛 409（可重试的业务错误，不是 500）。
 * 注意这里只做**只读**判重，不会让事务进入 aborted 状态，因此循环是安全的。
 */
@Service
public class BatchNumberAllocator {

    private static final Logger log = LoggerFactory.getLogger(BatchNumberAllocator.class);
    private static final int MAX_ATTEMPTS = 100;

    private final JdbcTemplate jdbc;

    public BatchNumberAllocator(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 分配当天下一个批次号：B&lt;yyyyMMdd&gt;-&lt;序号&gt;，序号至少两位、按日重置 */
    public String next() {
        LocalDate today = LocalDate.now();
        String dateText = today.format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            Integer seq = jdbc.queryForObject(
                "INSERT INTO mail_batch_no_seq (day, last_val) VALUES (?, 1) " +
                "ON CONFLICT (day) DO UPDATE SET last_val = mail_batch_no_seq.last_val + 1, " +
                "       updated_at = now() " +
                "RETURNING last_val", Integer.class, today);
            if (seq == null) continue;
            String candidate = format(dateText, seq);
            Integer used = jdbc.queryForObject(
                "SELECT count(*) FROM mail_batch WHERE batch_no = ?", Integer.class, candidate);
            if (used == null || used == 0) return candidate;
            log.warn("批次号 {} 已存在（计数器落后于历史数据），继续自增重取", candidate);
        }
        throw ApiException.conflict("批次号分配失败，请稍后重试");
    }

    /**
     * 序号格式化：1 → -01，99 → -99，100 → -100。
     * 保持"至少两位"，让批次号长度稳定，同时不因超过 99 个批次而冲突。
     */
    static String format(String dateText, int seq) {
        String n = seq < 10 ? "0" + seq : String.valueOf(seq);
        return "B" + dateText + "-" + n;
    }

    /**
     * 启动自检（幂等，可反复调用）：把计数器拉到历史最大序号，避免表被重建后撞号。
     *
     * @return 修正后的当日最大序号
     */
    public int syncWithExisting() {
        LocalDate today = LocalDate.now();
        String pattern = "B" + today.format(DateTimeFormatter.ofPattern("yyyyMMdd")) + "-%";
        List<Long> max = jdbc.queryForList(
            "SELECT COALESCE(MAX(CAST(SUBSTRING(batch_no FROM '-(\\d+)$') AS INT)), 0) " +
            "FROM mail_batch WHERE batch_no LIKE ?", Long.class, pattern);
        int want = max.isEmpty() || max.get(0) == null ? 0 : max.get(0).intValue();
        Integer cur = jdbc.queryForObject(
            "INSERT INTO mail_batch_no_seq (day, last_val) VALUES (?, ?) " +
            "ON CONFLICT (day) DO UPDATE SET last_val = GREATEST(mail_batch_no_seq.last_val, EXCLUDED.last_val), " +
            "       updated_at = now() RETURNING last_val", Integer.class, today, want);
        return cur == null ? want : cur;
    }
}