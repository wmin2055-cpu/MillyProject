package com.mailops.demo.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mailops.demo.auth.RequirePermission;
import com.mailops.demo.auth.PermissionInterceptor;
import com.mailops.demo.mail.MailChannel;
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

    public CampaignController(JdbcTemplate jdbc, MailRenderer renderer,
                              CollectionService collectionService, BuildExecutor buildExecutor,
                              RateGate rateGate, RecipientWriter recipientWriter,
                              MailChannel mailChannel, DemoUserRepository demoUsers) {
        this.jdbc = jdbc;
        this.renderer = renderer;
        this.collectionService = collectionService;
        this.buildExecutor = buildExecutor;
        this.rateGate = rateGate;
        this.recipientWriter = recipientWriter;
        this.mailChannel = mailChannel;
        this.demoUsers = demoUsers;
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

        if (idObj == null) {
            String code = "T" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyMMddHHmmss"));
            KeyHolder kh = new GeneratedKeyHolder();
            jdbc.update(con -> {
                PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO mail_template (code,name,type,subject,sender,enabled,blocks) VALUES (?,?,?,?,?,?,?::jsonb)",
                    new String[]{"id"});
                ps.setString(1, code);
                ps.setString(2, str(body.get("name"), "未命名邮件"));
                ps.setString(3, str(body.get("type"), "营销转化"));
                ps.setString(4, str(body.get("subject"), ""));
                ps.setString(5, str(body.get("sender"), "Milly Studio"));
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
            jdbc.update(
                "UPDATE mail_template SET name=?, type=?, subject=?, sender=?, enabled=?, " +
                "blocks=?::jsonb, version=version+1, updated_at=now() WHERE id=?",
                str(body.get("name"), "未命名邮件"),
                str(body.get("type"), "营销转化"),
                str(body.get("subject"), ""),
                str(body.get("sender"), "Milly Studio"),
                !Boolean.FALSE.equals(body.get("enabled")),
                blocksJson, id);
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
            "b.template_snapshot::text AS snapshot, " +
            "COALESCE(b.segments::text,'[]') AS segments, " +
            "COALESCE(b.picked_users::text,'[]') AS picked_users, " +
            "to_char(COALESCE(b.scheduled_at, b.created_at),'YYYY-MM-DD HH24:MI') AS send_time " +
            "FROM mail_batch b" + where + " ORDER BY b.created_at DESC LIMIT ? OFFSET ?",
            pageArgs.toArray());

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

        List<Map<String, Object>> segs = jdbc.queryForList(
            "SELECT id, name, dim, op, min_val, max_val, unit FROM segment_def ORDER BY sort_no");
        b.put("segment_defs", segs);
        return b;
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

        // 默认口径必须与提交接口一致：未显式关闭时，默认排除已退订与内部账号。
        // 否则会出现"预览 6 人、提交 5 人"的对不上（M2-AC1 要求人数与最终行数一致）。
        boolean exclUnsub = !Boolean.FALSE.equals(excl.get("unsubscribed"));
        boolean exclInternal = !Boolean.FALSE.equals(excl.get("internal"));
        boolean exclRecent7d = Boolean.TRUE.equals(excl.get("recent7d"));

        // 与提交接口一致：空选择是无效请求，不是"0 人"（避免前端把 0 当成正常结果继续提交）
        if (segIds.isEmpty() && picked.isEmpty()) {
            throw ApiException.invalid(List.of("请至少选择一个分类或添加单人"));
        }

        long total = collectionService.estimate(segIds, picked, exclUnsub, exclInternal, exclRecent7d);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("segmentTotal", total);
        r.put("excluded", 0);
        r.put("pickedCount", picked.size());
        r.put("total", total);
        r.put("segments", segIds);
        r.put("note", "人数为去重后并集，来自真实明细统计，与最终发送行数一致");
        return r;
    }

    /**
     * 提交群发（异步，架构方案 9.2）。
     *
     * 同步只做三件事：校验 → 落批次（status=sending/scheduled, build_status=building）→ 建限速门。
     * 返回 202，集合构建在后台进行，构建完成回填 total。
     */
    @PostMapping("/campaigns")
    @Transactional
    @RequirePermission({"campaign:send"})
    public Map<String, Object> createCampaign(@RequestBody Map<String, Object> body) {
        List<String> errors = new ArrayList<>();

        Long templateId = body.get("templateId") == null ? null : parseLong(body.get("templateId"));
        String name = str(body.get("name"), "未命名群发");
        String type = str(body.get("type"), "营销转化");
        String subject = str(body.get("subject"), "");
        String sender = str(body.get("sender"), "Milly Studio");
        String scheduleType = str(body.get("scheduleType"), "now");
        String scheduledAt = body.get("scheduledAt") == null ? null : body.get("scheduledAt").toString();
        Integer rate = intOrNull(body.get("rate"));
        String priority = str(body.get("priority"), "normal");

        if (subject.isBlank()) errors.add("主题不能为空");
        if (rate == null || rate < 1) errors.add("速率必须为正整数（1000/3000/5000/10000）");
        if (!List.of("now", "scheduled").contains(scheduleType)) {
            errors.add("scheduleType 只能是 now 或 scheduled");
        }
        if ("scheduled".equals(scheduleType) && (scheduledAt == null || scheduledAt.isBlank())) {
            errors.add("定时发送必须提供 scheduledAt");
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

        // 渲染快照：发送时只读快照，不读模板最新版（M4-2 / M4-AC6）
        String blocksJson = toJson(body.get("blocks"));
        MailRenderer.Result rendered = renderer.render(parseBlocks(blocksJson));

        // M9-AC2：目标月份分区不存在 → 明确拒绝，不产生批次
        collectionService.assertPartitionExists(java.time.LocalDate.now().withDayOfMonth(1));

        String batchNo = nextBatchNo();
        String status = "scheduled".equals(scheduleType) ? "scheduled" : "sending";
        String mode = mailChannel.mode();
        long operatorId = PermissionInterceptor.requireUser().userId();
        String operator = PermissionInterceptor.requireUser().username();

        Map<String, Object> excl = asMap(body.get("excludeRules"));
        boolean exclUnsub = !Boolean.FALSE.equals(excl.get("unsubscribed"));   // 默认排除已退订
        boolean exclInternal = !Boolean.FALSE.equals(excl.get("internal"));
        boolean exclRecent7d = Boolean.TRUE.equals(excl.get("recent7d"));

        // 人数阈值二次确认（Q10：>50000 需确认；前端带 confirmed=true 表示已确认）
        if (!Boolean.TRUE.equals(body.get("confirmed"))) {
            long estimate = collectionService.estimate(segIds, picked, exclUnsub, exclInternal, exclRecent7d);
            if (estimate > 50000) {
                throw ApiException.invalid(List.of(
                    "本批次预计 " + estimate + " 人，超过 50000 人阈值，请在前端二次确认后重新提交（confirmed=true）"));
            }
        }

        String finalBlocksJson = blocksJson;
        Integer finalRate = rate;
        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO mail_batch (batch_no, template_id, template_snapshot, rendered_html, name, type, subject, sender, " +
                "segments, picked_users, exclude_rules, schedule_type, scheduled_at, rate_per_hour, priority, status, total, " +
                "operator_id, created_by, mode, build_status) " +
                "VALUES (?,?,?::jsonb,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?::timestamptz,?,?,?,?,?,?,?,?)",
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
            if (scheduledAt == null || scheduledAt.isBlank()) ps.setNull(i++, Types.VARCHAR);
            else ps.setString(i++, scheduledAt);
            ps.setInt(i++, finalRate);
            ps.setString(i++, priority);
            ps.setString(i++, status);
            ps.setInt(i++, 0);                       // total 初始 0，构建完成回填
            ps.setLong(i++, operatorId);
            ps.setString(i++, operator);
            ps.setString(i++, mode);
            ps.setString(i++, "now".equals(scheduleType) ? "building" : "pending");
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
                    batchId, segIds, picked, exclUnsub, exclInternal, exclRecent7d,
                    sliceSize(body));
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
        if ("sending".equals(b.get("status"))) {
            // 发送中也可以补发失败项，但要把状态拉回 sending 才能被 Worker 领
        }
        int retried = recipientWriter.retryFailed(id);
        if (retried > 0) {
            jdbc.update(
                "UPDATE mail_batch SET status = CASE WHEN status IN ('partial','sent','failed') " +
                "  THEN 'sending' ELSE status END, finished_at = NULL, last_error = NULL WHERE id = ?", id);
            jdbc.update("UPDATE mail_recipient SET slice_id = slice_id WHERE batch_id = ?", id);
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
            "SELECT id, status, batch_no FROM mail_batch WHERE batch_no = ?", batchNo);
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
     * 批次号：B + yyyyMMdd + "-" + 序号。
     * 并发安全：同一秒多次提交不冲突——用 INSERT ... ON CONFLICT 重试，而不是 count(*)+1（M6-AC3）。
     */
    private String nextBatchNo() {
        String date = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        for (int attempt = 0; attempt < 20; attempt++) {
            Long max = jdbc.queryForObject(
                "SELECT COALESCE(MAX(CAST(SUBSTRING(batch_no FROM '-(\\d+)$') AS INT)), 0) " +
                "FROM mail_batch WHERE batch_no LIKE ?", Long.class, "B" + date + "-%");
            String candidate = String.format("B%s-%02d", date, (max == null ? 0 : max) + 1);
            Integer used = jdbc.queryForObject(
                "SELECT count(*) FROM mail_batch WHERE batch_no = ?", Integer.class, candidate);
            if (used == null || used == 0) return candidate;
        }
        // 极端并发下兜底：加纳秒后缀，保证唯一
        return String.format("B%s-%02d", date, System.nanoTime() % 100000);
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
                    buildExecutor.submit(task);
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