package com.mailops.demo.api;

import com.mailops.demo.render.MailRenderer;
import com.mailops.demo.render.MailRendererImpl;
import org.springframework.web.bind.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

@RestController
@RequestMapping("/api")
public class DemoController {

    private final MailRenderer renderer;
    private final JdbcTemplate jdbc;

    public DemoController(MailRenderer renderer, JdbcTemplate jdbc) {
        this.renderer = renderer;
        this.jdbc = jdbc;
    }

    /** 预览接口：编辑器每次变更防抖后调用，与群发使用同一个渲染器 */
    @PostMapping("/mail/preview")
    public MailRenderer.Result preview(@RequestBody List<MailRendererImpl.MailBlock> blocks) {
        return renderer.render(blocks);
    }

    /** 健康检查：验证 DB 连通 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("status", "UP");
        try {
            String v = jdbc.queryForObject("SELECT version()", String.class);
            r.put("database", v);
            r.put("dbOk", true);
        } catch (Exception e) {
            r.put("dbOk", false);
            r.put("dbError", e.getMessage());
        }
        return r;
    }

    /** 分类列表：验证 jsonb 与 SQL 读取 */
    @GetMapping("/segments")
    public List<Map<String, Object>> segments() {
        return jdbc.queryForList("SELECT id, dim, name, op, min_val, max_val, unit FROM segment_def ORDER BY sort_no");
    }

    /** 分类人数：验证只读统计查询 */
    @GetMapping("/segments/stats")
    public List<Map<String, Object>> stats() {
        return jdbc.queryForList(
            "SELECT s.segment_id, d.name, s.cnt, s.computed_at " +
            "FROM segment_stats s JOIN segment_def d ON d.id = s.segment_id ORDER BY d.sort_no");
    }

    /** 批次列表：验证分区表 join 与状态查询 */
    @GetMapping("/batches")
    public List<Map<String, Object>> batches() {
        return jdbc.queryForList(
            "SELECT batch_no, name, type, status, total, ok_cnt, fail_cnt, created_at " +
            "FROM mail_batch ORDER BY created_at DESC LIMIT 20");
    }

    /** 分区明细计数：验证声明式分区可查 */
    @GetMapping("/batches/{batchNo}/recipients")
    public Map<String, Object> recipients(@PathVariable String batchNo) {
        Map<String, Object> r = new LinkedHashMap<>();
        long total = jdbc.queryForObject(
            "SELECT count(*) FROM mail_recipient r JOIN mail_batch b ON b.id = r.batch_id WHERE b.batch_no = ?",
            Long.class, batchNo);
        long sent = jdbc.queryForObject(
            "SELECT count(*) FROM mail_recipient r JOIN mail_batch b ON b.id = r.batch_id WHERE b.batch_no = ? AND r.status = 'sent'",
            Long.class, batchNo);
        r.put("batchNo", batchNo);
        r.put("total", total);
        r.put("sent", sent);
        r.put("failed", total - sent);
        return r;
    }

    /** 单人模糊搜索：验证 pg_trgm（含两字中文词退化策略） */
    @GetMapping("/users/search")
    public List<Map<String, Object>> searchUsers(@RequestParam String kw) {
        // 两字词（含中文）trigram 无法形成三字符窗口，similarity 计分失效，改走前缀匹配
        if (kw != null && kw.length() <= 2) {
            return jdbc.queryForList(
                "SELECT id, nick, email, credits FROM demo_users " +
                "WHERE nick ILIKE ? || '%' OR nick ILIKE '%' || ? || '%' " +
                "   OR email ILIKE ? || '%' OR email ILIKE '%' || ? || '%' " +
                "ORDER BY (CASE WHEN nick ILIKE ? || '%' OR email ILIKE ? || '%' THEN 0 ELSE 1 END) " +
                "LIMIT 20",
                kw, kw, kw, kw, kw, kw);
        }
        // 三字及以上走 pg_trgm + similarity 排序
        return jdbc.queryForList(
            "SELECT id, nick, email, credits FROM demo_users " +
            "WHERE nick ILIKE '%' || ? || '%' OR email ILIKE '%' || ? || '%' " +
            "ORDER BY similarity(nick, ?) DESC LIMIT 20",
            kw, kw, kw);
    }
}