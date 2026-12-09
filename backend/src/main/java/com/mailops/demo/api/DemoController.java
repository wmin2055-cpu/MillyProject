package com.mailops.demo.api;

import com.mailops.demo.auth.RequirePermission;
import com.mailops.demo.mail.MailChannel;
import com.mailops.demo.render.MailRenderer;
import com.mailops.demo.render.MailRendererImpl;
import com.mailops.demo.worker.SendWorker;
import org.springframework.web.bind.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/**
 * 基础接口：预览、健康检查、分类、批次只读查询、单人搜索。
 *
 * 二期变化（架构方案 9.5 兼容性承诺）：
 * - /api/health **保持匿名**（监控探活不能失效），新增 mailMode / mailConfigError 字段
 * - 其余接口全部要求登录（M1-AC2），响应结构只新增字段、不改既有字段
 */
@RestController
@RequestMapping("/api")
public class DemoController {

    private final MailRenderer renderer;
    private final JdbcTemplate jdbc;
    private final MailChannel mailChannel;
    private final SendWorker sendWorker;

    public DemoController(MailRenderer renderer, JdbcTemplate jdbc,
                          MailChannel mailChannel, SendWorker sendWorker) {
        this.renderer = renderer;
        this.jdbc = jdbc;
        this.mailChannel = mailChannel;
        this.sendWorker = sendWorker;
    }

    /** 预览接口：编辑器每次变更防抖后调用，与群发使用同一个渲染器 */
    @PostMapping("/mail/preview")
    @RequirePermission({"template:read", "template:write"})
    public MailRenderer.Result preview(@RequestBody(required = false) List<MailRendererImpl.MailBlock> blocks) {
        return renderer.render(blocks == null ? List.of() : blocks);
    }

    /**
     * 健康检查：匿名可达（M1-AC2 例外）。
     * 新增 mailMode（real/simulated）与 mailConfigError，前端据此显示"模拟发送"横幅（3.4）。
     */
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
        r.put("mailMode", mailChannel.mode());
        r.put("mailProvider", mailChannel.provider());
        r.put("mailRequestedProvider", mailChannel.requestedProvider());
        if (mailChannel.configError() != null) {
            r.put("mailConfigError", mailChannel.configError());
        }
        r.put("mailChannel", mailChannel.describe());
        r.put("worker", sendWorker.stats());
        return r;
    }

    /** 分类列表 */
    @GetMapping("/segments")
    @RequirePermission({"segment:read"})
    public List<Map<String, Object>> segments() {
        return jdbc.queryForList("SELECT id, dim, name, op, min_val, max_val, unit FROM segment_def ORDER BY sort_no");
    }

    /** 分类人数 */
    @GetMapping("/segments/stats")
    @RequirePermission({"segment:read"})
    public List<Map<String, Object>> stats() {
        return jdbc.queryForList(
            "SELECT s.segment_id, d.name, s.cnt, s.computed_at " +
            "FROM segment_stats s JOIN segment_def d ON d.id = s.segment_id ORDER BY d.sort_no");
    }

    /** 批次列表（旧接口，保留兼容） */
    @GetMapping("/batches")
    @RequirePermission({"campaign:read"})
    public List<Map<String, Object>> batches() {
        return jdbc.queryForList(
            "SELECT batch_no, name, type, status, total, ok_cnt, fail_cnt, created_at " +
            "FROM mail_batch ORDER BY created_at DESC LIMIT 20");
    }

    /** 分区明细计数（旧接口，保留兼容） */
    @GetMapping("/batches/{batchNo}/recipients")
    @RequirePermission({"campaign:read"})
    public Map<String, Object> recipients(@PathVariable String batchNo) {
        Map<String, Object> r = new LinkedHashMap<>();
        long total = jdbc.queryForObject(
            "SELECT count(*) FROM mail_recipient r JOIN mail_batch b ON b.id = r.batch_id WHERE b.batch_no = ?",
            Long.class, batchNo);
        long sent = jdbc.queryForObject(
            "SELECT count(*) FROM mail_recipient r JOIN mail_batch b ON b.id = r.batch_id " +
            "WHERE b.batch_no = ? AND r.status = 'sent'", Long.class, batchNo);
        r.put("batchNo", batchNo);
        r.put("total", total);
        r.put("sent", sent);
        r.put("failed", total - sent);
        return r;
    }

    /** 单人模糊搜索（含两字中文词退化策略） */
    @GetMapping("/users/search")
    @RequirePermission({"segment:read"})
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
        return jdbc.queryForList(
            "SELECT id, nick, email, credits FROM demo_users " +
            "WHERE nick ILIKE '%' || ? || '%' OR email ILIKE '%' || ? || '%' " +
            "ORDER BY similarity(nick, ?) DESC LIMIT 20",
            kw, kw, kw);
    }
}