package com.mailops.demo.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/**
 * 提交幂等（评审 B-8，M6-AC1）。
 *
 * 口径（QA Q-01 已澄清，本任务按此实现）：**同报文幂等、不同报文各自成批**。
 * - 幂等键优先取客户端提供的 `requestId`（请求体）或 `Idempotency-Key`（请求头）：
 *   前端在"确认群发"页面生成一次，重试复用同一个键。
 * - 未提供时回落到**报文内容哈希**（name/subject/sender/type/segments/pickedUsers/
 *   excludeRules/blocks/rate/priority/scheduleType/scheduledAt）。内容哈希只在
 *   `mail.submit.idempotency-window-seconds`（默认 60 秒）窗口内生效——
 *   窗口是"双击/两人同时点确认"的保护，不是"永远不许再发同一封邮件"的枷锁。
 *
 * 实现要点：**先占位再落批次**。占位行与批次同处一个事务，失败一起回滚，
 * 不会留下"有幂等记录但没有批次"的幽灵数据。并发同键时，PG 唯一索引 +
 * `ON CONFLICT DO UPDATE ... WHERE 过期` 让后到者阻塞等待，先到者提交后，
 * 后到者能读到已提交的 batch_no 并按幂等语义返回同一批次（200，不是 409）。
 */
@Service
public class SubmitIdempotency {

    private static final Logger log = LoggerFactory.getLogger(SubmitIdempotency.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final int windowSeconds;

    public SubmitIdempotency(JdbcTemplate jdbc,
                             @Value("${mail.submit.idempotency-window-seconds:60}") int windowSeconds) {
        this.jdbc = jdbc;
        this.windowSeconds = Math.max(0, windowSeconds);
    }

    public int windowSeconds() {
        return windowSeconds;
    }

    /**
     * 幂等键：显式键优先，否则内容哈希。
     *
     * @param explicitKey 请求头 Idempotency-Key 或请求体 requestId，可为空
     * @param body        规范化后的请求报文
     */
    public String keyOf(String explicitKey, Map<String, Object> body) {
        if (explicitKey != null && !explicitKey.isBlank()) {
            return "k:" + truncate(explicitKey.trim(), 200);
        }
        return "h:" + contentHash(body);
    }

    /** 报文内容哈希（不含 name 里的时间戳等易变字段之外的业务输入全量参与） */
    public String contentHash(Map<String, Object> body) {
        StringBuilder sb = new StringBuilder();
        for (String k : List.of("name", "subject", "sender", "type", "rate", "priority",
                                "scheduleType", "scheduledAt")) {
            sb.append(k).append('=').append(String.valueOf(body.get(k))).append('\u0001');
        }
        for (String k : List.of("segments", "pickedUsers", "excludeRules", "blocks")) {
            sb.append(k).append('=').append(canonical(body.get(k))).append('\u0001');
        }
        return sha256(sb.toString());
    }

    /**
     * 占位。返回 true 表示本次持有该幂等键（可以继续创建批次）；
     * false 表示窗口内已有同一报文的批次，调用方应改用 {@link #existingBatchNo}。
     *
     * 注意必须用 query(...) 取列表而不是 queryForObject：
     * `ON CONFLICT DO UPDATE ... WHERE <未过期>` 在冲突且**未过期**时不会更新任何行，
     * `RETURNING` 就返回 0 行；queryForObject 遇到 0 行会抛
     * EmptyResultDataAccessException → 500，把"正常命中去重"变成服务端错误。
     */
    public boolean reserve(String idemKey, String batchNo) {
        List<Integer> got = jdbc.queryForList(
            "INSERT INTO mail_submit_idem (idem_key, batch_no, window_seconds) VALUES (?,?,?) " +
            "ON CONFLICT (idem_key) DO UPDATE SET batch_no = EXCLUDED.batch_no, " +
            "       created_at = now(), window_seconds = EXCLUDED.window_seconds " +
            " WHERE mail_submit_idem.created_at < now() - (? || ' seconds')::interval " +
            "RETURNING 1", Integer.class,
            idemKey, batchNo, windowSeconds, windowSeconds);
        return !got.isEmpty() && got.get(0) == 1;
    }

    /** 占位命中时查已有批次号；查不到返回 null（并发窗口内先到者尚未提交完成） */
    public String existingBatchNo(String idemKey) {
        List<String> rows = jdbc.queryForList(
            "SELECT batch_no FROM mail_submit_idem WHERE idem_key = ?", String.class, idemKey);
        if (rows.isEmpty()) return null;
        String batchNo = rows.get(0);
        Integer exists = jdbc.queryForObject(
            "SELECT count(*) FROM mail_batch WHERE batch_no = ?", Integer.class, batchNo);
        return exists != null && exists > 0 ? batchNo : null;
    }

    /** 清理过期占位（定时任务调用，避免表无限增长） */
    public int purgeExpired() {
        return jdbc.update(
            "DELETE FROM mail_submit_idem WHERE created_at < now() - (2 * interval '1 day')");
    }

    private static String canonical(Object o) {
        if (o == null) return "null";
        try {
            return JSON.writeValueAsString(o);
        } catch (Exception e) {
            return String.valueOf(o);
        }
    }

    private static String sha256(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("幂等键计算失败", e);
        }
    }

    private static String truncate(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max);
    }
}