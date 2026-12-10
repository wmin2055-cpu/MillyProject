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
    private final com.mailops.demo.service.DemoSourcePolicy demoPolicy;
    private final com.mailops.demo.service.DemoUserRepository demoUsers;

    public DemoController(MailRenderer renderer, JdbcTemplate jdbc,
                          MailChannel mailChannel, SendWorker sendWorker,
                          com.mailops.demo.service.DemoSourcePolicy demoPolicy,
                          com.mailops.demo.service.DemoUserRepository demoUsers) {
        this.renderer = renderer;
        this.jdbc = jdbc;
        this.mailChannel = mailChannel;
        this.sendWorker = sendWorker;
        this.demoPolicy = demoPolicy;
        this.demoUsers = demoUsers;
    }

    /** 预览接口：编辑器每次变更防抖后调用，与群发使用同一个渲染器 */
    @PostMapping("/mail/preview")
    @RequirePermission({"template:read", "template:write"})
    public MailRenderer.Result preview(@RequestBody(required = false) List<MailRendererImpl.MailBlock> blocks) {
        return renderer.render(blocks == null ? List.of() : blocks);
    }

    /**
     * 健康检查：匿名可达（M1-AC2 例外，监控探活不能失效）。
     *
     * 评审 I-7：匿名端点**只回最小信息**——`status` 与 `dbOk`（布尔）。
     * 之前它返回 `SELECT version()` 的完整版本串（含 PG 小版本，可直接对 CVE）、
     * `recipientSource`、`demoSourceAllowed`、worker 运行细节，等于给匿名指纹采集开了口子。
     * 详细诊断移到需要登录的 {@link #healthDetail()}。
     *
     * 保留字段：status / dbOk / mailMode / mailProvider / mailRequestedProvider / mailConfigError
     * —— 前端"模拟发送"横幅与运维探活的必需项，不含敏感信息。
     */
    @GetMapping("/health")
    public Map<String, Object> health() {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("status", "UP");
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            r.put("dbOk", true);
        } catch (Exception e) {
            r.put("dbOk", false);
        }
        r.put("mailMode", mailChannel.mode());
        r.put("mailProvider", mailChannel.provider());
        r.put("mailRequestedProvider", mailChannel.requestedProvider());
        if (mailChannel.configError() != null) {
            r.put("mailConfigError", mailChannel.configError());
        }
        return r;
    }

    /**
     * 详细健康检查（需登录）：把评审 I-7 挪出来的诊断信息集中在这里。
     * 含数据库版本、通道明细、收件人来源、worker 运行参数——排障需要，但不该匿名可见。
     */
    @GetMapping("/health/detail")
    @RequirePermission({"segment:read"})
    public Map<String, Object> healthDetail() {
        Map<String, Object> r = new LinkedHashMap<>(health());
        try {
            r.put("database", jdbc.queryForObject("SELECT version()", String.class));
        } catch (Exception e) {
            r.put("database", null);
        }
        r.put("mailChannel", mailChannel.describe());
        r.put("recipientSource", "demo_users");
        r.put("demoSourceAllowed", demoPolicy.allowed());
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
        return demoUsers.search(kw);
    }
}