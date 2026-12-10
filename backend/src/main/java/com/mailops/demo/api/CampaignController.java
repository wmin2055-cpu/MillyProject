package com.mailops.demo.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mailops.demo.auth.RequirePermission;
import com.mailops.demo.auth.PermissionInterceptor;
import com.mailops.demo.mail.MailChannel;
import com.mailops.demo.mail.Mask;
import com.mailops.demo.render.MailRenderer;
import com.mailops.demo.render.MailRendererImpl;
import com.mailops.demo.service.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.bind.annotation.*;

import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 模板 / 批次 / 群发 / 分类管理接口。
 *
 * 二期改造要点：
 * - 全部接口要求登录（M1-AC2），写操作按角色判权限（越权 403）
 * - 提交群发改为**异步构建**：同步只落批次 + 建限速门，2 秒内返回 202（M2-AC5）
 * - total 由真实明细行数回填，不再用比例系数估算（M2-AC1）
 * - 操作人取会话 user_id，忽略请求体里的 createdBy（M1-AC5）
 */
@RestController
@RequestMapping("/api")
public class CampaignController {

    private final JdbcTemplate jdbc;
    private final MailRenderer renderer;
    private final CollectionService collectionService;
    private final BuildExecutor buildExecutor;
    private final RateGate rateGate;
    private final RecipientWriter recipientWriter;
    private final MailChannel mailChannel;
    private final DemoUserRepository demoUsers;
    private final BatchNumberAllocator batchNoAllocator;
    private final SubmitIdempotency submitIdempotency;

    public CampaignController(JdbcTemplate jdbc, MailRenderer renderer,
                              CollectionService collectionService, BuildExecutor buildExecutor,
                              RateGate rateGate, RecipientWriter recipientWriter,
                              MailChannel mailChannel, DemoUserRepository demoUsers,
                              BatchNumberAllocator batchNoAllocator, SubmitIdempotency submitIdempotency) {
        this.jdbc = jdbc;
        this.renderer = renderer;
        this.collectionService = collectionService;
        this.buildExecutor = buildExecutor;
        this.rateGate = rateGate;
        this.recipientWriter = recipientWriter;
        this.mailChannel = mailChannel;
        this.demoUsers = demoUsers;
        this.batchNoAllocator = batchNoAllocator;
        this.submitIdempotency = submitIdempotency;
    }

    // ==================== 模板 ====================

    @GetMapping("/templates")
    @RequirePermission({"template:read"})
    public List<Map<String, Object>> listTemplates() {
        return jdbc.queryForList(
            "SELECT id, code, name, type, subject, sender, enabled, version, " +
            "to_char(updated_at,'YYYY-MM-DD HH24:MI') AS updated FROM mail_template ORDER BY updated_at DESC");
    }

    @GetMapping("/templates/{id}")
    @RequirePermission({"template:read"})
    public Map<String, Object> getTemplate(@PathVariable Long id) {
        // 模板不存在要返回 404，不能让 queryForMap 抛异常变 500
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, code, name, type, subject, sender, enabled, blocks::text AS blocks, version " +
            "FROM mail_template WHERE id = ?", id);
        if (rows.isEmpty()) throw ApiException.notFound("模板不存在：" + id);
        return rows.get(0);
    }

    @PostMapping("/templates")
    @Transactional
    @RequirePermission({"template:write"})
    public Map<String, Object> saveTemplate(@RequestBody Map<String, Object> body) {
        Object idObj = body.get("id");
        String blocksJson = toJson(body.get("blocks"));
        Map<String, Object> r = new LinkedHashMap<>();
        // 操作人取会话，忽略请求体（M1-AC5）
        Long operatorId = PermissionInterceptor.requireUser().userId();

        // 字段级校验（评审 P2-2）：与 DDL 对齐，超长直接 422 指明字段，不撞列宽变 500。
        // mail_template.name VARCHAR(128) / subject VARCHAR(255) / sender VARCHAR(128) / type VARCHAR(32)
        String name = str(body.get("name"), "未命名邮件");
        String subject = str(body.get("subject"), "");
        String sender = str(body.get("sender"), "Milly Studio");
        String type = str(body.get("type"), "营销转化");
        List<String> errors = new ArrayList<>();
        errors.addAll(checkLength("name（模板名称）", name, 128));
        errors.addAll(checkLength("subject（邮件主题）", subject, 255));
        errors.addAll(checkLength("sender（发件人）", sender, 128));
        errors.addAll(checkLength("type（邮件类型）", type, 32));
        if (!errors.isEmpty()) throw ApiException.invalid(errors);

        if (idObj == null) {
            String code = "T" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyMMddHHmmss"));
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO mail_template (code,name,type,subject,sender,enabled,blocks) VALUES (?,?,?,?,?,?,?::jsonb)",
                    new String[]{"id"});
                ps.setString(1, code);
                ps.setString(2, name);
                ps.setString(3, type);
                ps.setString(4, subject);
                ps.setString(5, sender);
                ps.setBoolean(6, !Boolean.FALSE.equals(body.get("enabled")));
                ps.setString(7, blocksJson);
                return ps;
            }, kh);
            r.put("id", kh.getKey());
            r.put("code", code);
            r.put("created", true);
            audit("mail_template", String.valueOf(kh.getKey()), "create", operatorId, null, body.get("name"));
        } else {
            Long id = Long.valueOf(idObj.toString());
            // 更新不存在的模板要 404，不能静默成功（否则前端以为保存了）
            int n = jdbc.update(
                "UPDATE mail_template SET name=?, type=?, subject=?, sender=?, enabled=?, " +
                "blocks=?::jsonb, version=version+1, updated_at=now() WHERE id=?",
                name, type, subject, sender,
                !Boolean.FALSE.equals(body.get("enabled")),
                blocksJson, id);
            if (n == 0) throw ApiException.notFound("模板不存在：" + id);
            r.put("id", id);
            r.put("updated", true);
            audit("mail_template", String.valueOf(id), "update", operatorId, null, body.get("name"));
        }
        return r;
    }

    // ==================== 批次列表（P1） ====================

    @GetMapping("/campaigns")
    @RequirePermission({"campaign:read"})
    public Map<String, Object> listCampaigns(
            @RequestParam(required = false) String kw,
            @RequestParam(required = false) String type,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {

        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> args = new ArrayList<>();

        if (kw != null && !kw.isBlank()) {
            where.append(" AND (b.name ILIKE ? OR b.subject ILIKE ? OR b.batch_no ILIKE ?)");
            String like = "%" + kw.trim() + "%";
            args.add(like); args.add(like); args.add(like);
        }
        if (type != null && !type.isBlank() && !"全部".equals(type)) {
            where.append(" AND b.type = ?");
            args.add(type);
        }
        if (status != null && !status.isBlank() && !"全部".equals(status)) {
            where.append(" AND b.status = ?");
            args.add(mapStatusToDb(status));
        }

        Long total = jdbc.queryForObject(
            "SELECT count(*) FROM mail_batch b" + where, Long.class, args.toArray());

        List<Object> pageArgs = new ArrayList<>(args);
        pageArgs.add(Math.min(Math.max(size, 1), 200));
        pageArgs.add((Math.max(page, 1) - 1) * Math.min(Math.max(size, 1), 200));

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT b.id, b.batch_no, b.name, b.type, b.subject, b.status, " +
            "b.total, b.ok_cnt, b.fail_cnt, b.inflight_cnt, b.bounce_cnt, b.complaint_cnt, " +
            "b.mode, b.build_status, b.rate_per_hour, b.schedule_type, " +
            "COALESCE(b.segments::text,'[]') AS segments, " +
            "COALESCE(b.picked_users::text,'[]') AS picked_users, " +
            "to_char(COALESCE(b.scheduled_at, b.created_at),'YYYY-MM-DD HH24:MI') AS send_time " +
            "FROM mail_batch b" + where + " ORDER BY b.created_at DESC LIMIT ? OFFSET ?",
            pageArgs.toArray());
        // 评审 I-6：列表页用不到 template_snapshot（一行可能是几百 KB），只在详情/复用返回。
        // 评审 P3-1：picked_users 里的邮箱在这里就脱敏，前端只展示不还原（S3-AC3 同一套标准）。
        rows.forEach(CampaignController::maskPickedUsers);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("rows", rows);
        r.put("total", total);
        r.put("page", page);
        r.put("size", size);
        return r;
    }

    /** 批次详情（P5）。reach_rate 语义改为"提交成功率"但字段名保留（9.5 兼容性承诺） */
    @GetMapping("/campaigns/{batchNo}")
    @RequirePermission({"campaign:read"})
    public Map<String, Object> getCampaign(@PathVariable String batchNo) {
        // 用 batchOrFail 保证不存在时返回 404 NOT_FOUND（不是 500）
        batchOrFail(batchNo);
        Map<String, Object> b = jdbc.queryForMap(
            "SELECT id, batch_no, name, type, subject, sender, status, total, ok_cnt, fail_cnt, " +
            "inflight_cnt, bounce_cnt, complaint_cnt, mode, build_status, slice_cnt, " +
            "rate_per_hour, priority, schedule_type, rendered_html, template_snapshot::text AS snapshot, " +
            "COALESCE(segments::text,'[]') AS segments, COALESCE(picked_users::text,'[]') AS picked_users, " +
            "COALESCE(exclude_rules::text,'{}') AS exclude_rules, last_error, " +
            "to_char(started_at,'YYYY-MM-DD HH24:MI:SS') AS started_at, " +
            "to_char(finished_at,'YYYY-MM-DD HH24:MI:SS') AS finished_at, " +
            "to_char(COALESCE(scheduled_at, created_at),'YYYY-MM-DD HH24:MI') AS send_time " +
            "FROM mail_batch WHERE batch_no = ?", batchNo);

        long reach = num(b.get("total"));
        long okc = num(b.get("ok_cnt"));
        long fail = num(b.get("fail_cnt"));
        b.put("reach_rate", reach > 0 ? Math.round(okc * 10000.0 / reach) / 100.0 : 0);
        b.put("progress_pct", reach > 0
                ? Math.round((okc + fail) * 1000.0 / reach) / 10.0 : 0.0);
        b.put("submission_success_rate", reach > 0
                ? Math.round(okc * 10000.0 / reach) / 100.0 : 0.0);
        b.put("note", "mode=real 时 ok_cnt 为服务商已接受数（提交成功率）；接入回执后另提供 deliveryRate");

        // 评审 P3-1 / I-5：picked_users 的邮箱脱敏后再出接口。
        // 同时给出 masked 标记，前端据此知道"这是脱敏值，不要指望能拿来提交"——
        // 提交侧已改为只按 id 匹配（CollectionService），所以脱敏不影响复用/再次群发。
        maskPickedUsers(b);

        List<Map<String, Object>> segs = jdbc.queryForList(
            "SELECT id, name, dim, op, min_val, max_val, unit FROM segment_def ORDER BY sort_no");
        b.put("segment_defs", segs);
        return b;
    }

    /**
     * 把行里 picked_users（JSON 文本）解析后逐个脱敏邮箱，写回 picked_users（文本）与 picked_users_masked。
     *
     * 为什么不直接 SQL 层做：需要在 JSON 数组里逐个改字段，PG 侧要写一串 jsonb 函数，
     * 可读性差且容易在 NULL/非数组形状上出错；行数上限是分页 200，Java 侧处理代价可忽略。
     * 解析失败时**保留原值不脱敏也不回报错**是不行的（那就是泄漏），因此失败时清空成 []。
     */
    @SuppressWarnings("unchecked")
    static void maskPickedUsers(Map<String, Object> row) {
        Object raw = row.get("picked_users");
        if (raw == null) return;
        try {
            Object parsed = JSON.readValue(raw.toString(), Object.class);
            if (!(parsed instanceof List<?> list)) {
                row.put("picked_users", "[]");
                return;
            }
            List<Map<String, Object>> out = new ArrayList<>();
            for (Object o : list) {
                if (!(o instanceof Map<?, ?> m)) continue;
                Map<String, Object> item = new LinkedHashMap<>((Map<String, Object>) m);
                Object email = item.get("email");
                if (email != null) {
                    item.put("email", Mask.email(email.toString()));
                    item.put("emailMasked", true);
                }
                out.add(item);
            }
            row.put("picked_users", JSON.writeValueAsString(out));
        } catch (Exception e) {
            // 解析不了就清空：宁可让页面显示空列表，也不把可能含明文邮箱的原文透出去
            row.put("picked_users", "[]");
        }
    }

    /** 删除批次（admin） */
    @DeleteMapping("/campaigns/{batchNo}")
    @Transactional
    @RequirePermission({"batch:delete"})
    public Map<String, Object> deleteCampaign(@PathVariable String batchNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, status FROM mail_batch WHERE batch_no=?", batchNo);
        if (rows.isEmpty()) throw ApiException.notFound("批次不存在：" + batchNo);
        long id = num(rows.get(0).get("id"));
        String status = (String) rows.get(0).get("status");
        if ("sending".equals(status)) {
            throw ApiException.conflict("发送中的批次不能删除，请先暂停");
        }
        jdbc.update("DELETE FROM mail_recipient_op WHERE recipient_id IN " +
                    "(SELECT id FROM mail_recipient WHERE batch_id=?)", id);
        jdbc.update("DELETE FROM mail_recipient WHERE batch_id=?", id);
        jdbc.update("DELETE FROM mail_batch WHERE id=?", id);
        audit("mail_batch", batchNo, "delete", PermissionInterceptor.requireUser().userId(), status, null);
        return Map.of("deleted", true, "batchNo", batchNo);
    }

    // ==================== 提交群发（P4） ====================

    /**
     * 预览收件人人数：**真实 SQL 统计**，不用比例系数（M2-AC1 / S1-AC1）。
     * 与构建用同一套条件，只把 INSERT 换成 SELECT count(*)。
     */
    @PostMapping("/campaigns/estimate")
    @RequirePermission({"campaign:read", "campaign:send"})
    public Map<String, Object> estimate(@RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> req = body == null ? Map.of() : body;
        List<String> segIds = asStringList(req.get("segments"));
        List<Map<String, Object>> picked = asMapList(req.get("pickedUsers"));
        Map<String, Object> excl = asMap(req.get("excludeRules"));

        // 退订/内部账号是强制排除（M2-AC4 / M7-3）：请求体里的开关不再影响口径，
        // 只有 excludeRecent7d 是真正可选。这样"预览人数 == 最终行数"恒成立。
        boolean exclRecent7d = Boolean.TRUE.equals(excl.get("recent7d"));

        // 与提交接口一致：空选择是无效请求，不是"0 人"（避免前端把 0 当成正常结果继续提交）
        if (segIds.isEmpty() && picked.isEmpty()) {
            throw ApiException.invalid(List.of("请至少选择一个分类或添加单人"));
        }

        long total = collectionService.estimate(segIds, picked, exclRecent7d);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("segmentTotal", total);
        r.put("excluded", 0);
        r.put("pickedCount", picked.size());
        r.put("total", total);
        r.put("segments", segIds);
        r.put("note", "人数为去重后并集，来自真实明细统计，与最终发送行数一致；已强制排除退订与内部账号");
        return r;
    }

    /**
     * 提交群发（异步，架构方案 9.2）。
     *
     * 同步只做三件事：校验 → 落批次（status=sending/scheduled, build_status=building）→ 建限速门。
     * 返回 202，集合构建在后台进行，构建完成回填 total。
     *
     * 幂等（评审 B-8 / M6-AC1）：幂等键优先取请求头 `Idempotency-Key` 或请求体 `requestId`；
     * 都没有时用报文内容哈希（仅在 mail.submit.idempotency-window-seconds 窗口内生效）。
     * 命中已有键 → 直接返回原批次号与 200 语义（幂等，不是 409），不会重复建批次、不会重复投递。
     */
    @PostMapping("/campaigns")
    @Transactional
    @RequirePermission({"campaign:send"})
    public Map<String, Object> createCampaign(
            @RequestBody Map<String, Object> body,
            @RequestHeader(value = "Idempotency-Key", required = false) String idemHeader) {
        List<String> errors = new ArrayList<>();

        Long templateId = body.get("templateId") == null ? null : parseLong(body.get("templateId"));
        String name = str(body.get("name"), "未命名群发");
        String type = str(body.get("type"), "营销转化");
        String subject = str(body.get("subject"), "");
        String sender = str(body.get("sender"), "Milly Studio");
        String scheduleType = str(body.get("scheduleType"), "now");
        String scheduledAtRaw = body.get("scheduledAt") == null ? null : body.get("scheduledAt").toString();
        Integer rate = intOrNull(body.get("rate"));
        String priority = str(body.get("priority"), "normal");

        // ---------- 字段级校验（评审 P2-2：不再让超长文本撞列宽变 500） ----------
        // 长度上限与 DDL 对齐：mail_batch.name VARCHAR(128) / subject VARCHAR(255) / sender VARCHAR(128)
        errors.addAll(checkLength("name（批次名称）", name, 128));
        errors.addAll(checkLength("subject（邮件主题）", subject, 255));
        errors.addAll(checkLength("sender（发件人）", sender, 128));
        errors.addAll(checkLength("type（邮件类型）", type, 32));

        if (subject.isBlank()) errors.add("主题不能为空");
        if (rate == null || rate < 1) errors.add("速率必须为正整数（1000/3000/5000/10000）");
        if (!List.of("now", "scheduled").contains(scheduleType)) {
            errors.add("scheduleType 只能是 now 或 scheduled");
        }
        if ("scheduled".equals(scheduleType) && (scheduledAtRaw == null || scheduledAtRaw.isBlank())) {
            errors.add("定时发送必须提供 scheduledAt");
        }
        // 定时时间必须是**未来**（评审 P2-2 派生：过去时间会让调度器立刻把批次当到期处理，
        // 与用户"定时到某天"的意图相反）。允许 60 秒内的时钟偏差。
        String scheduledAt = null;
        if ("scheduled".equals(scheduleType) && scheduledAtRaw != null && !scheduledAtRaw.isBlank()) {
            java.time.OffsetDateTime parsed = parseScheduledAt(scheduledAtRaw);
            if (parsed == null) {
                errors.add("scheduledAt 格式非法，应为 ISO 时间（推荐带偏移：2026-12-09T10:00:00+08:00）");
            } else if (parsed.toInstant().isBefore(java.time.Instant.now().minusSeconds(60))) {
                errors.add("scheduledAt 不能是过去时间（" + scheduledAtRaw + "）");
            } else {
                // 统一按 Asia/Shanghai 落库，避免服务器时区不同导致整体偏移（评审 S-3）
                scheduledAt = parsed.atZoneSameInstant(java.time.ZoneId.of("Asia/Shanghai"))
                        .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ssXXX"));
            }
        }

        List<String> segIds = asStringList(body.get("segments"));
        List<Map<String, Object>> picked = asMapList(body.get("pickedUsers"));
        if (segIds.isEmpty() && picked.isEmpty()) {
            errors.add("请至少选择一个分类或添加单人");
        }
        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }

        // M2-AC7：数据源为演示表且未显式开启 → 422，且在渲染/落库之前就拒（不产生批次）
        collectionService.assertNotDemoSource();

        // ---------- 幂等占位（评审 B-8） ----------
        // 先算键、先占位，再建批次：占位与批次同事务，失败一起回滚，不留幽灵记录。
        String idemKey = submitIdempotency.keyOf(
                idemHeader == null ? firstNonBlank(body.get("requestId")) : idemHeader, body);
        String batchNo = batchNoAllocator.next();
        if (!submitIdempotency.reserve(idemKey, batchNo)) {
            // 窗口内已有同一报文的批次：返回原批次号（幂等语义 200，不是 409），
            // 调用方拿到的是"那次提交的结果"，不产生第二个批次号、不重复投递。
            String existing = submitIdempotency.existingBatchNo(idemKey);
            if (existing != null) {
                Map<String, Object> row = jdbc.queryForMap(
                    "SELECT batch_no, status, total, build_status, mode FROM mail_batch WHERE batch_no = ?",
                    existing);
                Map<String, Object> dup = new LinkedHashMap<>();
                dup.put("batchNo", row.get("batch_no"));
                dup.put("status", row.get("status"));
                dup.put("buildStatus", row.get("build_status"));
                dup.put("mode", row.get("mode"));
                dup.put("total", row.get("total"));
                dup.put("idempotent", true);
                dup.put("message", "重复提交已识别，返回原批次 " + existing + "（未创建新批次）");
                return dup;
            }
            // 极端情况：占位行存在但批次尚未可见（并发先到者还没提交完）
            throw ApiException.conflict("相同请求正在处理中，请稍后查询批次列表（幂等键已占用）");
        }

        // 渲染快照：发送时只读快照，不读模板最新版（M4-2 / M4-AC6）
        String blocksJson = toJson(body.get("blocks"));
        MailRenderer.Result rendered = renderer.render(parseBlocks(blocksJson));

        // M9-AC2：目标月份分区不存在 → 明确拒绝，不产生批次
        collectionService.assertPartitionExists(java.time.LocalDate.now().withDayOfMonth(1));

        String status = "scheduled".equals(scheduleType) ? "scheduled" : "sending";
        String mode = mailChannel.mode();
        long operatorId = PermissionInterceptor.requireUser().userId();
        String operator = PermissionInterceptor.requireUser().username();

        Map<String, Object> excl = asMap(body.get("excludeRules"));
        // 退订/内部账号强制排除，不再读请求体开关；只有 recent7d 可选
        boolean exclRecent7d = Boolean.TRUE.equals(excl.get("recent7d"));

        // 人数阈值二次确认（Q10：>50000 需确认；前端带 confirmed=true 表示已确认）
        if (!Boolean.TRUE.equals(body.get("confirmed"))) {
            long estimate = collectionService.estimate(segIds, picked, exclRecent7d);
            if (estimate > 50000) {
                throw ApiException.invalid(List.of(
                    "本批次预计 " + estimate + " 人，超过 50000 人阈值，请在前端二次确认后重新提交（confirmed=true）"));
            }
        }

        String finalBlocksJson = blocksJson;
        Integer finalRate = rate;
        String finalScheduledAt = scheduledAt;
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO mail_batch (batch_no, template_id, template_snapshot, rendered_html, name, type, subject, sender, " +
                "segments, picked_users, exclude_rules, schedule_type, scheduled_at, rate_per_hour, priority, status, total, " +
                "operator_id, created_by, mode, build_status, build_started_at) " +
                "VALUES (?,?,?::jsonb,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?::timestamptz,?,?,?,?,?,?,?,?,?)",
                new String[]{"id"});
            int i = 1;
            ps.setString(i++, batchNo);
            if (templateId == null) ps.setNull(i++, Types.BIGINT); else ps.setLong(i++, templateId);
            ps.setString(i++, finalBlocksJson);
            ps.setString(i++, rendered.html());
            ps.setString(i++, name);
            ps.setString(i++, type);
            ps.setString(i++, subject);
            ps.setString(i++, sender);
            ps.setString(i++, toJson(body.get("segments")));
            ps.setString(i++, toJson(body.get("pickedUsers")));
            ps.setString(i++, toJson(body.get("excludeRules")));
            ps.setString(i++, scheduleType);
            if (finalScheduledAt == null || finalScheduledAt.isBlank()) ps.setNull(i++, Types.VARCHAR);
            else ps.setString(i++, finalScheduledAt);
            ps.setInt(i++, finalRate);
            ps.setString(i++, priority);
            ps.setString(i++, status);
            ps.setInt(i++, 0);                       // total 初始 0，构建完成回填
            ps.setLong(i++, operatorId);
            ps.setString(i++, operator);
            ps.setString(i++, mode);
            ps.setString(i++, "now".equals(scheduleType) ? "building" : "pending");
            if ("now".equals(scheduleType)) ps.setTimestamp(i++, Timestamp.from(java.time.Instant.now()));
            else ps.setNull(i++, Types.TIMESTAMP);
            return ps;
        }, kh);

        long batchId = Objects.requireNonNull(kh.getKey()).longValue();

        // 限速门就位（预约式 pacing，全局共享一行）
        rateGate.ensureGate(batchId, finalRate);

        // 立即批次：提交后台集合构建
        if ("now".equals(scheduleType)) {
            jdbc.update("UPDATE mail_batch SET started_at = now() WHERE id = ?", batchId);
            // 必须等事务提交后再交给后台线程：构建线程是另一条连接，
            // 在本方法事务提交前看不到这条 mail_batch，写 mail_batch_slice 会
            // 撞 mail_batch_slice_batch_id_fkey 外键违约，批次直接转 failed
            // （QA 报告的 P1-1「构建随机卡死/失败」就是这个竞态）。
            BuildExecutor.BuildTask task = new BuildExecutor.BuildTask(
                    batchId, segIds, picked, exclRecent7d, sliceSize(body));
            submitAfterCommit(task);
        }

        audit("mail_batch", batchNo, "create", operatorId, null, name);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("batchNo", batchNo);
        r.put("status", status);
        r.put("buildStatus", "now".equals(scheduleType) ? "building" : "pending");
        r.put("mode", mode);
        r.put("total", 0);
        r.put("ratePerHour", finalRate);
        r.put("warnings", rendered.warnings());
        r.put("message", "now".equals(scheduleType)
                ? "已受理，收件人构建中" + (mailChannel.isSimulated() ? "（当前为模拟发送，未真实投递）" : "")
                : "已受理，将于 " + scheduledAt + " 开始发送");
        return r;
    }

    /**
     * 重新构建（评审 B-4 的新增入口）。
     *
     * 用途：批次停在 build_status='failed'（构建报错/回写失败/僵尸兜底置失败）时，
     * 运营可在详情页点「重新构建」把收件人集合重建一次，不必重新提交整批。
     *
     * 状态校验：只允许 failed / pending 且未终结的批次重建；building 表示正在构建
     * （重复点会重复重建，唯一索引能挡住行重复但会浪费 IO），明确 409。
     * sending/sent/partial/cancelled 不允许——那会二次投递。
     */
    @PostMapping("/campaigns/{batchNo}/rebuild")
    @RequirePermission({"campaign:send"})
    public Map<String, Object> rebuild(@PathVariable String batchNo) {
        Map<String, Object> b = batchOrFail(batchNo);
        long id = num(b.get("id"));
        String status = String.valueOf(b.get("status"));
        String buildStatus = String.valueOf(b.get("build_status"));
        if ("building".equals(buildStatus)) {
            throw ApiException.conflict("该批次正在构建中，请稍后刷新查看");
        }
        if (!List.of("pending", "failed").contains(buildStatus)) {
            throw ApiException.conflict("只有构建失败或未构建的批次可以重新构建（当前 buildStatus=" + buildStatus + "）");
        }
        if (List.of("sent", "partial", "cancelled").contains(status)) {
            throw ApiException.conflict("已终结的批次不能重新构建（当前 status=" + status + "），如需再次群发请用「再次群发」");
        }

        // 条件更新：并发点两次只会有一次成功，避免重复排队构建
        int n = jdbc.update(
            "UPDATE mail_batch SET build_status = 'building', build_started_at = now(), " +
            "       build_attempts = build_attempts + 1, last_error = NULL, " +
            "       status = CASE WHEN status IN ('draft','failed') THEN 'sending' ELSE status END, " +
            "       started_at = COALESCE(started_at, now()) " +
            " WHERE id = ? AND build_status = ?", id, buildStatus);
        if (n == 0) throw ApiException.conflict("批次状态已变化，请刷新后重试");

        try {
            buildExecutor.submitFromDb(id);
        } catch (ApiException e) {
            // 队列满：回滚 build_status，避免批次卡在 building 等僵尸兜底
            jdbc.update("UPDATE mail_batch SET build_status = ?, build_attempts = GREATEST(build_attempts - 1, 0) WHERE id = ?",
                    buildStatus, id);
            throw e;
        }
        audit("mail_batch", batchNo, "rebuild", PermissionInterceptor.requireUser().userId(),
                buildStatus, "building");
        return Map.of("batchNo", batchNo, "buildStatus", "building",
                "message", "已重新提交构建，构建完成后 total 会自动回填");
    }

    /** 再次群发：读取原批次配置 */
    @GetMapping("/campaigns/{batchNo}/reuse")
    @RequirePermission({"campaign:read"})
    public Map<String, Object> reuse(@PathVariable String batchNo) {
        batchOrFail(batchNo);
        return jdbc.queryForMap(
            "SELECT name, type, subject, sender, template_snapshot::text AS blocks, " +
            "COALESCE(segments::text,'[]') AS segments, COALESCE(picked_users::text,'[]') AS picked_users, " +
            "COALESCE(exclude_rules::text,'{}') AS exclude_rules, rate_per_hour, priority " +
            "FROM mail_batch WHERE batch_no=?", batchNo);
    }

    // ==================== 暂停 / 恢复 / 取消 / 重试失败项 ====================

    @PostMapping("/campaigns/{batchNo}/pause")
    @RequirePermission({"campaign:send"})
    public Map<String, Object> pause(@PathVariable String batchNo) {
        Map<String, Object> b = batchOrFail(batchNo);
        long id = num(b.get("id"));
        if (!"sending".equals(b.get("status"))) {
            throw ApiException.conflict("只有发送中的批次可以暂停（当前状态：" + b.get("status") + "）");
        }
        // 条件更新：并发下只有一个请求生效，不会互相覆盖
        int n = jdbc.update(
            "UPDATE mail_batch SET status = 'paused', paused_at = now() " +
            "WHERE id = ? AND status = 'sending'", id);
        if (n == 0) {
            throw ApiException.conflict("批次状态已变化，请刷新后重试");
        }
        audit("mail_batch", batchNo, "pause", PermissionInterceptor.requireUser().userId(), "sending", "paused");
        return Map.of("status", "paused", "batchNo", batchNo);
    }

    @PostMapping("/campaigns/{batchNo}/resume")
    @RequirePermission({"campaign:send"})
    public Map<String, Object> resume(@PathVariable String batchNo) {
        Map<String, Object> b = batchOrFail(batchNo);
        long id = num(b.get("id"));
        if (!"paused".equals(b.get("status"))) {
            throw ApiException.conflict("只有已暂停的批次可以恢复（当前状态：" + b.get("status") + "）");
        }
        int n = jdbc.update(
            "UPDATE mail_batch SET status = 'sending', paused_at = NULL " +
            "WHERE id = ? AND status = 'paused'", id);
        if (n == 0) throw ApiException.conflict("批次状态已变化，请刷新后重试");
        audit("mail_batch", batchNo, "resume", PermissionInterceptor.requireUser().userId(), "paused", "sending");
        return Map.of("status", "sending", "batchNo", batchNo);
    }

    @PostMapping("/campaigns/{batchNo}/cancel")
    @RequirePermission({"campaign:send"})
    public Map<String, Object> cancel(@PathVariable String batchNo) {
        Map<String, Object> b = batchOrFail(batchNo);
        long id = num(b.get("id"));
        String status = (String) b.get("status");
        // M3-5：取消只对"定时未开始"与"已暂停未发完"生效；发送中必须先暂停
        if (!List.of("scheduled", "draft", "paused").contains(status)) {
            throw ApiException.conflict("当前状态不可取消（" + status + "）：发送中的批次只能暂停");
        }
        int n = jdbc.update(
            "UPDATE mail_batch SET status = 'cancelled', cancelled_at = now(), " +
            "       cancel_reason = ?, finished_at = COALESCE(finished_at, now()) " +
            " WHERE id = ? AND status = ?", "运营取消", id, status);
        if (n == 0) throw ApiException.conflict("批次状态已变化，请刷新后重试");
        // 未发的明细一并置 cancelled，避免 Worker 继续领
        jdbc.update("UPDATE mail_recipient SET status = 'cancelled', lease_until = NULL " +
                    "WHERE batch_id = ? AND status = 'pending'", id);
        audit("mail_batch", batchNo, "cancel", PermissionInterceptor.requireUser().userId(), status, "cancelled");
        return Map.of("status", "cancelled", "batchNo", batchNo);
    }

    /** 重试失败项：仅重置 failed/dead 行为 pending，已 sent 的行不受影响（M5-AC4） */
    @PostMapping("/campaigns/{batchNo}/retry-failed")
    @RequirePermission({"batch:retry"})
    public Map<String, Object> retryFailed(@PathVariable String batchNo) {
        Map<String, Object> b = batchOrFail(batchNo);
        long id = num(b.get("id"));
        // 评审 S-1：删除空 if 块（原注释说"发送中也可以补发"，无实际语句）。
        // 实现上 retryFailed 只重置 failed/dead 行，sending 中也可以安全调用——
        // 状态拉回在下面的 UPDATE 里统一处理。
        int retried = recipientWriter.retryFailed(id);
        if (retried > 0) {
            jdbc.update(
                "UPDATE mail_batch SET status = CASE WHEN status IN ('partial','sent','failed') " +
                "  THEN 'sending' ELSE status END, finished_at = NULL, last_error = NULL WHERE id = ?", id);
            // 评审 S-2：原 `slice_id = slice_id` 是无操作（作者大概想"重算分片"），
            // 改为真正刷新分片统计（refreshSlices 按明细聚合重写 ok/fail/total）。
            recipientWriter.refreshSlices(id);
            audit("mail_batch", batchNo, "retry-failed", PermissionInterceptor.requireUser().userId(),
                    null, retried + " 条");
        }
        return Map.of("retried", retried, "batchNo", batchNo);
    }

    // ==================== 分类管理（P3，admin） ====================

    @GetMapping("/segments/manage")
    @RequirePermission({"segment:manage"})
    public List<Map<String, Object>> listSegmentsManage() {
        return jdbc.queryForList(
            "SELECT d.id, d.dim, d.name, d.op, d.min_val, d.max_val, d.unit, d.is_preset, " +
            "to_char(d.updated_at,'YYYY-MM-DD') AS updated, COALESCE(s.cnt,0) AS cnt " +
            "FROM segment_def d LEFT JOIN segment_stats s ON s.segment_id=d.id ORDER BY d.sort_no");
    }

    /** 保存阈值（含区间校验）。仅 admin（M1-AC3：运营调此接口 403） */
    @PostMapping("/segments/manage")
    @Transactional
    @RequirePermission({"segment:manage"})
    public Map<String, Object> saveSegments(@RequestBody(required = false) List<Map<String, Object>> items) {
        if (items == null) items = List.of();
        List<String> errors = new ArrayList<>();

        for (Map<String, Object> it : items) {
            String op = str(it.get("op"), "fixed");
            String name = str(it.get("name"), str(it.get("id"), "?"));
            Integer min = intOrNull(it.get("min_val"));
            Integer max = intOrNull(it.get("max_val"));
            if ("fixed".equals(op)) continue;
            if (min == null) { errors.add(name + "：下限不能为空"); continue; }
            if (min < 0) errors.add(name + "：下限不能为负数");
            if ("range".equals(op)) {
                if (max == null) errors.add(name + "：区间类必须填上限");
                else if (max < min) errors.add(name + "：上限(" + max + ")不能小于下限(" + min + ")");
            }
        }

        if (errors.isEmpty()) {
            Map<String, List<Map<String, Object>>> byDim = new LinkedHashMap<>();
            for (Map<String, Object> it : items) {
                if ("fixed".equals(str(it.get("op"), "fixed"))) continue;
                byDim.computeIfAbsent(str(it.get("dim"), ""), k -> new ArrayList<>()).add(it);
            }
            for (Map.Entry<String, List<Map<String, Object>>> e : byDim.entrySet()) {
                List<Map<String, Object>> list = e.getValue();
                list.sort(Comparator.comparingInt(m ->
                        intOrNull(m.get("min_val")) == null ? 0 : intOrNull(m.get("min_val"))));
                for (int i = 0; i < list.size() - 1; i++) {
                    if (intOrNull(list.get(i).get("max_val")) == null) {
                        errors.add(e.getKey() + "：「" + str(list.get(i).get("name"), "")
                                + "」上不封顶，其后不能再有同类分类（与「"
                                + str(list.get(i + 1).get("name"), "") + "」重叠）");
                        break;
                    }
                }
                if (!errors.isEmpty()) continue;
                for (int i = 1; i < list.size(); i++) {
                    Integer prevMax = intOrNull(list.get(i - 1).get("max_val"));
                    Integer curMin = intOrNull(list.get(i).get("min_val"));
                    if (prevMax != null && curMin != null && curMin <= prevMax) {
                        errors.add(e.getKey() + "：区间重叠 —— 「" + str(list.get(i - 1).get("name"), "")
                                + "」上限 " + prevMax + " 与「" + str(list.get(i).get("name"), "")
                                + "」下限 " + curMin + " 冲突");
                    }
                }
            }
        }

        if (!errors.isEmpty()) {
            throw ApiException.invalid(errors);
        }

        long operatorId = PermissionInterceptor.requireUser().userId();
        for (Map<String, Object> it : items) {
            String id = str(it.get("id"), "");
            Map<String, Object> before = jdbc.queryForMap(
                "SELECT min_val, max_val FROM segment_def WHERE id = ?", id);
            jdbc.update("UPDATE segment_def SET min_val=?, max_val=?, updated_at=now() WHERE id=?",
                intOrNull(it.get("min_val")), intOrNull(it.get("max_val")), id);
            audit("segment_def", id, "update-threshold", operatorId,
                    before.toString(), it.toString());
        }
        return Map.of("saved", true, "message", "阈值已保存，人数将异步重算", "recomputing", true);
    }

    @PostMapping("/segments/manage/reset")
    @Transactional
    @RequirePermission({"segment:manage"})
    public Map<String, Object> resetSegments() {
        Object[][] defaults = {
            {"high", 500, null}, {"mid", 100, 499}, {"low", 1, 99},
            {"recent", 7, 29}, {"midlogin", 30, 89}, {"long", 90, null}
        };
        for (Object[] d : defaults) {
            jdbc.update("UPDATE segment_def SET min_val=?, max_val=?, updated_at=now() WHERE id=?",
                d[1], d[2], d[0]);
        }
        audit("segment_def", "*", "reset-threshold", PermissionInterceptor.requireUser().userId(), null, "默认值");
        return Map.of("reset", true, "message", "已恢复默认阈值");
    }

    /** 分类人数重算（S1）：按 segment_def 阈值真实统计，写入 segment_stats */
    @PostMapping("/segments/recompute")
    @RequirePermission({"segment:manage"})
    public Map<String, Object> recomputeSegments() {
        int n = collectionService.recomputeSegmentStats();
        return Map.of("recomputed", n, "message", "分类人数已按当前阈值重算");
    }

    // ==================== 单人搜索（P4） ====================

    @GetMapping("/users/pick")
    @RequirePermission({"segment:read", "campaign:send"})
    public List<Map<String, Object>> pickUsers(@RequestParam String kw) {
        return demoUsers.pick(kw);
    }

    // ==================== 工具 ====================

    private Map<String, Object> batchOrFail(String batchNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, status, batch_no, build_status FROM mail_batch WHERE batch_no = ?", batchNo);
        if (rows.isEmpty()) throw ApiException.notFound("批次不存在：" + batchNo);
        return rows.get(0);
    }

    /** 审计留痕（S4）。失败不影响主流程，只记日志，绝不因为审计拖垮业务 */
    private void audit(String type, String id, String action, long operatorId,
                       Object before, Object after) {
        try {
            jdbc.update(
                "INSERT INTO mail_audit_log (target_type, target_id, action, operator, before_val, after_val) " +
                "VALUES (?,?,?,?,?::jsonb,?::jsonb)",
                type, id, action, String.valueOf(operatorId),
                before == null ? null : toJson(before),
                after == null ? null : toJson(after));
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(CampaignController.class)
                    .warn("审计写入失败（不影响业务）：{} {} {} {}", type, id, action, e.getMessage());
        }
    }

    /**
     * 批次号：B + yyyyMMdd + "-" + 序号，序号按日重置、并发由数据库计数器保证（评审 B-7）。
     * 卸载到 {@link BatchNumberAllocator}：单行原子自增，20 并发必得 20 个不同号。
     */
    private String nextBatchNo() {
        return batchNoAllocator.next();
    }

    /** 长度校验（与 DDL 列宽对齐）。返回错误列表，空列表表示通过。 */
    private static List<String> checkLength(String field, String value, int max) {
        if (value == null) return List.of();
        if (value.length() <= max) return List.of();
        return List.of(field + " 超长：" + value.length() + " 字符，上限 " + max + " 字符");
    }

    /**
     * 解析 scheduledAt（评审 S-3）：支持带偏移的 ISO（2026-12-09T10:00:00+08:00）、
     * 不带偏移的本地时间（2026-12-09T10:00:00 按 Asia/Shanghai 解释）、
     * 以及空格分隔的 "2026-12-09 10:00:00"。解析失败返回 null。
     */
    static java.time.OffsetDateTime parseScheduledAt(String raw) {
        String s = raw.trim().replace(' ', 'T');
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        try {
            return java.time.OffsetDateTime.parse(s);
        } catch (Exception ignored) {
        }
        try {
            return java.time.LocalDateTime.parse(s)
                    .atZone(zone).toOffsetDateTime();
        } catch (Exception ignored) {
        }
        try {
            return java.time.LocalDate.parse(s).atStartOfDay(zone).toOffsetDateTime();
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String firstNonBlank(Object... candidates) {
        for (Object o : candidates) {
            if (o != null && !o.toString().isBlank()) return o.toString().trim();
        }
        return null;
    }

    /**
     * 事务提交后再把构建任务交给后台线程（修复 P1-1 构建竞态）。
     *
     * 背景：createCampaign 带 @Transactional，构建线程用的是另一条连接。
     * 若在事务内 submit，构建线程读不到尚未提交的 mail_batch 行，
     * assignSlices 写 mail_batch_slice 时触发
     * mail_batch_slice_batch_id_fkey 外键违约，批次被标成 failed（明细全 pending）。
     * 没有事务上下文时（理论上不会发生）直接提交即可。
     */
    private void submitAfterCommit(BuildExecutor.BuildTask task) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            buildExecutor.submit(task);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    buildExecutor.submitAfterCommit(task);
                } catch (Exception e) {
                    // 事务已提交、批次已落库：队列满也不能把 429 抛给调用方（响应已成型），
                    // 改为把批次标成 failed，运营可在详情页看到原因并用「重试」恢复。
                    org.slf4j.LoggerFactory.getLogger(CampaignController.class)
                            .error("批次 {} 构建任务提交失败", task.batchId(), e);
                    jdbc.update(
                        "UPDATE mail_batch SET build_status = 'failed', last_error = ?, " +
                        "       status = CASE WHEN status = 'sending' THEN 'failed' ELSE status END, " +
                        "       finished_at = COALESCE(finished_at, now()) WHERE id = ?",
                        "构建任务提交失败：" + e.getMessage(), task.batchId());
                }
            }
        });
    }

    private int sliceSize(Map<String, Object> body) {
        Integer n = intOrNull(body.get("sliceSize"));
        return (n == null || n < 100) ? 5000 : Math.min(n, 50000);
    }

    private List<MailRendererImpl.MailBlock> parseBlocks(String blocksJson) {
        try {
            List<?> raw = new ObjectMapper().readValue(blocksJson, List.class);
            List<MailRendererImpl.MailBlock> out = new ArrayList<>();
            for (Object o : raw) {
                out.add(new ObjectMapper().convertValue(o, MailRendererImpl.MailBlock.class));
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    private static Long parseLong(Object o) {
        try { return Long.valueOf(o.toString().trim()); } catch (Exception e) { return null; }
    }

    private static long num(Object o) {
        return o == null ? 0 : ((Number) o).longValue();
    }

    private static String mapStatusToDb(String ui) {
        return switch (ui) {
            case "已发送" -> "sent";
            case "发送中" -> "sending";
            case "定时待发送" -> "scheduled";
            case "发送失败" -> "failed";
            case "已暂停" -> "paused";
            case "已取消" -> "cancelled";
            case "部分失败" -> "partial";
            default -> ui;
        };
    }

    private static String str(Object o, String def) {
        return o == null || o.toString().isBlank() ? def : o.toString();
    }

    private static Integer intOrNull(Object o) {
        if (o == null || o.toString().isBlank() || "null".equals(o.toString())) return null;
        try { return (int) Double.parseDouble(o.toString()); } catch (Exception e) { return null; }
    }

    private static List<String> asStringList(Object o) {
        if (o instanceof List<?> l) {
            List<String> r = new ArrayList<>();
            for (Object x : l) r.add(String.valueOf(x));
            return r;
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> asMapList(Object o) {
        if (o instanceof List<?> l) {
            List<Map<String, Object>> r = new ArrayList<>();
            for (Object x : l) if (x instanceof Map) r.add((Map<String, Object>) x);
            return r;
        }
        return List.of();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : Map.of();
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private static String toJson(Object o) {
        try { return JSON.writeValueAsString(o == null ? List.of() : o); }
        catch (Exception e) { return "[]"; }
    }
}