package com.mailops.demo.api;

import com.mailops.demo.auth.RequirePermission;
import com.mailops.demo.mail.Mask;
import com.mailops.demo.service.ApiException;
import com.mailops.demo.service.RateGate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 进度与明细（架构方案 9.3，M8 / S3）。
 *
 * 关键性能纪律：
 * - /progress 只读 mail_batch 计数器，不聚合明细（实测 0-1ms vs 39ms）
 * - /recipients 才聚合，且 errorBreakdown 只在 page=1 返回
 * - 邮箱一律脱敏（S3-AC3）
 */
@RestController
@RequestMapping("/api/campaigns")
public class ProgressController {

    private final JdbcTemplate jdbc;
    private final RateGate rateGate;

    public ProgressController(JdbcTemplate jdbc, RateGate rateGate) {
        this.jdbc = jdbc;
        this.rateGate = rateGate;
    }

    /** 轻量进度轮询（前端 10 秒一次）。只读计数器。 */
    @GetMapping("/{batchNo}/progress")
    @RequirePermission({"campaign:read"})
    public Map<String, Object> progress(@PathVariable String batchNo) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, status, total, ok_cnt, fail_cnt, inflight_cnt, bounce_cnt, complaint_cnt, " +
            "       build_status, mode, rate_per_hour, finished_at IS NOT NULL AS finished " +
            "FROM mail_batch WHERE batch_no = ?", batchNo);
        if (rows.isEmpty()) throw ApiException.notFound("批次不存在：" + batchNo);
        Map<String, Object> b = rows.get(0);

        long total = num(b.get("total"));
        long ok = num(b.get("ok_cnt"));
        long fail = num(b.get("fail_cnt"));
        long inflight = num(b.get("inflight_cnt"));
        long bounce = num(b.get("bounce_cnt"));
        long complaint = num(b.get("complaint_cnt"));

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("batchNo", batchNo);
        r.put("status", b.get("status"));
        r.put("buildStatus", b.get("build_status"));
        r.put("mode", b.get("mode"));
        r.put("total", total);
        r.put("ok", ok);
        r.put("fail", fail);
        r.put("inflight", inflight);
        r.put("bounce", bounce);
        r.put("complaint", complaint);
        r.put("progressPct", total > 0 ? Math.round((ok + fail) * 1000.0 / total) / 10.0 : 0.0);
        // 口径纪律（M8-AC2/AC4）：未接回执只有"提交成功率"，接入回执才有"送达率"
        r.put("submissionSuccessRate", total > 0 ? Math.round(ok * 10000.0 / total) / 100.0 : 0.0);
        r.put("finished", Boolean.TRUE.equals(b.get("finished")));
        r.put("simulated", "simulated".equals(b.get("mode")));
        RateGate.RateState rs = rateGate.state(num(b.get("id")));
        r.put("ratePerHour", rs.ratePerHour() > 0 ? rs.ratePerHour() : num(b.get("rate_per_hour")));
        return r;
    }

    /**
     * 明细分页（S3）。邮箱脱敏，errorBreakdown 只在 page=1 返回。
     * 状态筛选支持：all / sent / failed / inflight / pending / bounced / complained / cancelled
     */
    @GetMapping("/{batchNo}/recipients")
    @RequirePermission({"campaign:read"})
    public Map<String, Object> recipients(@PathVariable String batchNo,
                                          @RequestParam(defaultValue = "all") String status,
                                          @RequestParam(defaultValue = "1") int page,
                                          @RequestParam(defaultValue = "50") int size) {
        long batchId = batchIdOrFail(batchNo);
        int p = Math.max(1, page);
        int s = Math.min(Math.max(size, 1), 200);

        String statusWhere = switch (status == null ? "all" : status) {
            case "sent" -> " AND status = 'sent'";
            case "failed" -> " AND status IN ('failed','dead')";
            case "inflight" -> " AND status = 'sending'";
            case "pending" -> " AND status = 'pending'";
            case "bounced" -> " AND status = 'bounced'";
            case "complained" -> " AND status = 'complained'";
            case "cancelled" -> " AND status = 'cancelled'";
            default -> "";
        };

        Long total = jdbc.queryForObject(
            "SELECT count(*) FROM mail_recipient WHERE batch_id = ?" + statusWhere, Long.class, batchId);

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT status, email, attempts, error_code, error_msg, bounce_code, bounce_msg, " +
            "       to_char(sent_at,'YYYY-MM-DD HH24:MI:SS') AS sent_at " +
            "FROM mail_recipient WHERE batch_id = ?" + statusWhere + " " +
            "ORDER BY id LIMIT ? OFFSET ?", batchId, s, (p - 1) * s);

        // 脱敏：序列化前统一处理，不让完整邮箱出现在响应里
        List<Map<String, Object>> masked = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("email", Mask.email((String) row.get("email")));
            m.put("status", row.get("status"));
            m.put("attempts", row.get("attempts"));
            m.put("errorCode", row.get("error_code"));
            m.put("errorMsg", row.get("error_msg"));
            m.put("bounceCode", row.get("bounce_code"));
            m.put("sentAt", row.get("sent_at"));
            masked.add(m);
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("rows", masked);
        r.put("total", total == null ? 0 : total);
        r.put("page", p);
        r.put("size", s);
        if (p == 1) {
            // 只在第一页聚合错误分布，避免翻页重复扫描（9.3）
            List<Map<String, Object>> breakdown = jdbc.queryForList(
                "SELECT COALESCE(error_code,'UNKNOWN') AS code, count(*) AS cnt " +
                "FROM mail_recipient WHERE batch_id = ? AND status IN ('failed','dead') " +
                "GROUP BY 1 ORDER BY cnt DESC LIMIT 20", batchId);
            Map<String, Long> map = new LinkedHashMap<>();
            for (Map<String, Object> row : breakdown) {
                map.put((String) row.get("code"), num(row.get("cnt")));
            }
            r.put("errorBreakdown", map);
        }
        return r;
    }

    private long batchIdOrFail(String batchNo) {
        List<Long> ids = jdbc.queryForList(
            "SELECT id FROM mail_batch WHERE batch_no = ?", Long.class, batchNo);
        if (ids.isEmpty()) throw ApiException.notFound("批次不存在：" + batchNo);
        return ids.get(0);
    }

    private static long num(Object o) {
        return o == null ? 0 : ((Number) o).longValue();
    }
}