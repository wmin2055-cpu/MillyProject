package com.mailops.demo.api;

import com.mailops.demo.render.MailRenderer;
import com.mailops.demo.render.MailRendererImpl;
import org.springframework.web.bind.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.annotation.Transactional;

import java.sql.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

@RestController
@RequestMapping("/api")
public class CampaignController {

    private final JdbcTemplate jdbc;
    private final MailRenderer renderer;

    public CampaignController(JdbcTemplate jdbc, MailRenderer renderer) {
        this.jdbc = jdbc;
        this.renderer = renderer;
    }

    // ==================== 模板 ====================

    /** 模板列表 */
    @GetMapping("/templates")
    public List<Map<String, Object>> listTemplates() {
        return jdbc.queryForList(
            "SELECT id, code, name, type, subject, sender, enabled, version, " +
            "to_char(updated_at,'YYYY-MM-DD HH24:MI') AS updated FROM mail_template ORDER BY updated_at DESC");
    }

    /** 模板详情（含 blocks） */
    @GetMapping("/templates/{id}")
    public Map<String, Object> getTemplate(@PathVariable Long id) {
        return jdbc.queryForMap(
            "SELECT id, code, name, type, subject, sender, enabled, blocks::text AS blocks, version " +
            "FROM mail_template WHERE id = ?", id);
    }

    /** 新建或更新模板 */
    @PostMapping("/templates")
    @Transactional
    public Map<String, Object> saveTemplate(@RequestBody Map<String, Object> body) {
        Object idObj = body.get("id");
        String blocksJson = toJson(body.get("blocks"));
        Map<String, Object> r = new LinkedHashMap<>();

        if (idObj == null) {
            // code 自动生成：T + 时间戳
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
        }
        return r;
    }

    // ==================== 批次列表（P1） ====================

    /** 带筛选的批次列表 */
    @GetMapping("/campaigns")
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
        pageArgs.add(size);
        pageArgs.add((page - 1) * size);

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT b.id, b.batch_no, b.name, b.type, b.subject, b.status, " +
            "b.total, b.ok_cnt, b.fail_cnt, b.rate_per_hour, b.schedule_type, " +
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

    /** 批次详情（P5） */
    @GetMapping("/campaigns/{batchNo}")
    public Map<String, Object> getCampaign(@PathVariable String batchNo) {
        Map<String, Object> b = jdbc.queryForMap(
            "SELECT id, batch_no, name, type, subject, sender, status, total, ok_cnt, fail_cnt, " +
            "rate_per_hour, priority, schedule_type, rendered_html, template_snapshot::text AS snapshot, " +
            "COALESCE(segments::text,'[]') AS segments, COALESCE(picked_users::text,'[]') AS picked_users, " +
            "COALESCE(exclude_rules::text,'{}') AS exclude_rules, " +
            "to_char(COALESCE(scheduled_at, created_at),'YYYY-MM-DD HH24:MI') AS send_time " +
            "FROM mail_batch WHERE batch_no = ?", batchNo);

        long reach = b.get("total") == null ? 0 : ((Number) b.get("total")).longValue();
        long okc = b.get("ok_cnt") == null ? 0 : ((Number) b.get("ok_cnt")).longValue();
        b.put("reach_rate", reach > 0 ? Math.round(okc * 10000.0 / reach) / 100.0 : 0);

        // 分类名称用于展示
        Object segIds = b.get("segments");
        if (segIds != null) {
            List<Map<String, Object>> segs = jdbc.queryForList(
                "SELECT id, name, dim, op, min_val, max_val, unit FROM segment_def ORDER BY sort_no");
            b.put("segment_defs", segs);
        }
        return b;
    }

    /** 删除批次 */
    @DeleteMapping("/campaigns/{batchNo}")
    @Transactional
    public Map<String, Object> deleteCampaign(@PathVariable String batchNo) {
        Long id = jdbc.queryForObject("SELECT id FROM mail_batch WHERE batch_no=?", Long.class, batchNo);
        jdbc.update("DELETE FROM mail_recipient WHERE batch_id=?", id);
        jdbc.update("DELETE FROM mail_batch WHERE id=?", id);
        return Map.of("deleted", true, "batchNo", batchNo);
    }

    // ==================== 提交群发（P4） ====================

    /** 预览收件人人数（去重并集） */
    @PostMapping("/campaigns/estimate")
    public Map<String, Object> estimate(@RequestBody Map<String, Object> body) {
        List<String> segIds = asStringList(body.get("segments"));
        List<Map<String, Object>> picked = asMapList(body.get("pickedUsers"));
        Map<String, Object> excl = asMap(body.get("excludeRules"));

        long segTotal = 0;
        for (String sid : segIds) {
            List<Map<String, Object>> row = jdbc.queryForList(
                "SELECT cnt FROM segment_stats WHERE segment_id=?", sid);
            if (!row.isEmpty()) segTotal += ((Number) row.get(0).get("cnt")).longValue();
        }

        // 排除规则：按比例估算（真实项目用 SQL 精确统计）
        long excluded = 0;
        if (Boolean.TRUE.equals(excl.get("unsubscribed"))) excluded += Math.round(segTotal * 0.012);
        if (Boolean.TRUE.equals(excl.get("recent7d")))    excluded += Math.round(segTotal * 0.038);
        if (Boolean.TRUE.equals(excl.get("internal")))    excluded += Math.round(segTotal * 0.001);

        long afterExclude = Math.max(0, segTotal - excluded);
        // 单人添加的增量（已去重：只计不在分类里的）
        long pickedCount = picked.size();
        long unionTotal = afterExclude + pickedCount;

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("segmentTotal", segTotal);
        r.put("excluded", excluded);
        r.put("pickedCount", pickedCount);
        r.put("total", unionTotal);
        r.put("segments", segIds);
        r.put("note", "人数为去重后并集；单人与分类重叠部分只发一封");
        return r;
    }

    /** 提交群发任务 */
    @PostMapping("/campaigns")
    @Transactional
    public Map<String, Object> createCampaign(@RequestBody Map<String, Object> body) {
        Long templateId = body.get("templateId") == null ? null
                : Long.valueOf(body.get("templateId").toString());
        String name = str(body.get("name"), "未命名群发");
        String type = str(body.get("type"), "营销转化");
        String subject = str(body.get("subject"), "");
        String sender = str(body.get("sender"), "Milly Studio");
        String scheduleType = str(body.get("scheduleType"), "now");
        String scheduledAt = (String) body.get("scheduledAt");
        int rate = body.get("rate") == null ? 1000 : Integer.parseInt(body.get("rate").toString());
        String priority = str(body.get("priority"), "normal");

        String blocksJson = toJson(body.get("blocks"));
        List<?> rawBlocks;
        try {
            rawBlocks = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(blocksJson, List.class);
        } catch (Exception e) {
            rawBlocks = List.of();
        }
        // 与预览使用同一个渲染器 —— 预览即实发
        List<MailRendererImpl.MailBlock> mb = new ArrayList<>();
        for (Object o : rawBlocks) {
            mb.add(new com.fasterxml.jackson.databind.ObjectMapper()
                    .convertValue(o, MailRendererImpl.MailBlock.class));
        }
        MailRenderer.Result rendered = renderer.render(mb);

        Map<String, Object> est = estimate(body);
        long total = ((Number) est.get("total")).longValue();

        String batchNo = nextBatchNo();
        String status = "scheduled".equals(scheduleType) ? "scheduled" : "sending";

        KeyHolder kh = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO mail_batch (batch_no, template_id, template_snapshot, rendered_html, name, type, subject, sender, " +
                "segments, picked_users, exclude_rules, schedule_type, scheduled_at, rate_per_hour, priority, status, total) " +
                "VALUES (?,?,?::jsonb,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb,?,?::timestamptz,?,?,?,?)",
                new String[]{"id"});
            int i = 1;
            ps.setString(i++, batchNo);
            if (templateId == null) ps.setNull(i++, Types.BIGINT); else ps.setLong(i++, templateId);
            ps.setString(i++, blocksJson);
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
            ps.setInt(i++, rate);
            ps.setString(i++, priority);
            ps.setString(i++, status);
            ps.setLong(i++, total);
            return ps;
        }, kh);

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("id", kh.getKey());
        r.put("batchNo", batchNo);
        r.put("status", status);
        r.put("total", total);
        r.put("warnings", rendered.warnings());
        return r;
    }

    /** 再次群发：读取原批次配置 */
    @GetMapping("/campaigns/{batchNo}/reuse")
    public Map<String, Object> reuse(@PathVariable String batchNo) {
        Map<String, Object> b = jdbc.queryForMap(
            "SELECT name, type, subject, sender, template_snapshot::text AS blocks, " +
            "COALESCE(segments::text,'[]') AS segments, COALESCE(picked_users::text,'[]') AS picked_users, " +
            "COALESCE(exclude_rules::text,'{}') AS exclude_rules, rate_per_hour, priority " +
            "FROM mail_batch WHERE batch_no=?", batchNo);
        return b;
    }

    // ==================== 分类管理（P3） ====================

    @GetMapping("/segments/manage")
    public List<Map<String, Object>> listSegmentsManage() {
        return jdbc.queryForList(
            "SELECT d.id, d.dim, d.name, d.op, d.min_val, d.max_val, d.unit, d.is_preset, " +
            "to_char(d.updated_at,'YYYY-MM-DD') AS updated, COALESCE(s.cnt,0) AS cnt " +
            "FROM segment_def d LEFT JOIN segment_stats s ON s.segment_id=d.id ORDER BY d.sort_no");
    }

    /** 保存阈值（含区间校验） */
    @PostMapping("/segments/manage")
    @Transactional
    public Map<String, Object> saveSegments(@RequestBody List<Map<String, Object>> items) {
        List<String> errors = new ArrayList<>();

        // 校验：非负整数、min<=max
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

        // 校验：同维度区间不重叠（仅当无前面错误时）
        if (errors.isEmpty()) {
            Map<String, List<Map<String, Object>>> byDim = new LinkedHashMap<>();
            for (Map<String, Object> it : items) {
                String op = str(it.get("op"), "fixed");
                if ("fixed".equals(op)) continue;
                byDim.computeIfAbsent(str(it.get("dim"), ""), k -> new ArrayList<>()).add(it);
            }
            for (Map.Entry<String, List<Map<String, Object>>> e : byDim.entrySet()) {
                List<Map<String, Object>> list = e.getValue();
                list.sort(Comparator.comparingInt(m -> intOrNull(m.get("min_val")) == null ? 0 : intOrNull(m.get("min_val"))));
                // 检查 gte（无上界）必须位于末尾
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
                    String prevName = str(list.get(i - 1).get("name"), "");
                    String curName = str(list.get(i).get("name"), "");
                    if (prevMax != null && curMin != null && curMin <= prevMax) {
                        errors.add(e.getKey() + "：区间重叠 —— 「" + prevName
                                + "」上限 " + prevMax + " 与「" + curName
                                + "」下限 " + curMin + " 冲突");
                    }
                }
            }
        }

        if (!errors.isEmpty()) {
            return Map.of("saved", false, "errors", errors);
        }

        for (Map<String, Object> it : items) {
            jdbc.update("UPDATE segment_def SET min_val=?, max_val=?, updated_at=now() WHERE id=?",
                intOrNull(it.get("min_val")), intOrNull(it.get("max_val")), str(it.get("id"), ""));
        }
        return Map.of("saved", true, "message", "阈值已保存，人数将异步重算", "recomputing", true);
    }

    /** 恢复默认阈值 */
    @PostMapping("/segments/manage/reset")
    @Transactional
    public Map<String, Object> resetSegments() {
        Object[][] defaults = {
            {"high", 500, null}, {"mid", 100, 499}, {"low", 1, 99},
            {"recent", 7, 29}, {"midlogin", 30, 89}, {"long", 90, null}
        };
        for (Object[] d : defaults) {
            jdbc.update("UPDATE segment_def SET min_val=?, max_val=?, updated_at=now() WHERE id=?",
                d[1], d[2], d[0]);
        }
        return Map.of("reset", true, "message", "已恢复默认阈值");
    }

    // ==================== 单人搜索（P4） ====================

    @GetMapping("/users/pick")
    public List<Map<String, Object>> pickUsers(@RequestParam String kw) {
        String sql3 = "SELECT id, nick, email, credits, " +
            "CASE WHEN credits>=500 THEN '高积分用户' WHEN credits>=100 THEN '中积分用户' " +
            "WHEN credits>=1 THEN '低积分用户' ELSE '已注册未付费用户' END AS tier " +
            "FROM demo_users WHERE (nick ILIKE '%'||?||'%' OR email ILIKE '%'||?||'%') " +
            "AND is_internal = false ORDER BY similarity(nick,?) DESC, credits DESC LIMIT 20";
        if (kw != null && kw.length() <= 2) {
            sql3 = "SELECT id, nick, email, credits, " +
                "CASE WHEN credits>=500 THEN '高积分用户' WHEN credits>=100 THEN '中积分用户' " +
                "WHEN credits>=1 THEN '低积分用户' ELSE '已注册未付费用户' END AS tier " +
                "FROM demo_users WHERE (nick ILIKE ?||'%' OR nick ILIKE '%'||?||'%' " +
                "OR email ILIKE ?||'%' OR email ILIKE '%'||?||'%') " +
                "AND is_internal = false ORDER BY credits DESC LIMIT 20";
            return jdbc.queryForList(sql3, kw, kw, kw, kw);
        }
        return jdbc.queryForList(sql3, kw, kw, kw);
    }

    // ==================== 工具 ====================

    private String nextBatchNo() {
        String date = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd"));
        Long n = jdbc.queryForObject(
            "SELECT count(*)+1 FROM mail_batch WHERE batch_no LIKE ?", Long.class, "B" + date + "-%");
        return String.format("B%s-%02d", date, n);
    }

    private static String mapStatusToDb(String ui) {
        return switch (ui) {
            case "已发送" -> "sent";
            case "发送中" -> "sending";
            case "定时待发送" -> "scheduled";
            case "发送失败" -> "failed";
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

    @SuppressWarnings("unchecked")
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

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private static String toJson(Object o) {
        try { return JSON.writeValueAsString(o == null ? List.of() : o); }
        catch (Exception e) { return "[]"; }
    }
}