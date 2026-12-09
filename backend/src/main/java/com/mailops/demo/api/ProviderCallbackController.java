package com.mailops.demo.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mailops.demo.mail.Mask;
import com.mailops.demo.service.BatchCounter;
import com.mailops.demo.service.RecipientWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 服务商回执回调（架构方案 9.4 / 3.5，S2）。
 *
 * 三条铁律：
 * 1. 必须幂等：唯一索引 (provider, provider_msg_id, event_type, event_time) 去重，
 *    服务商重推只记一条（S2-AC2）
 * 2. 必须先落库再处理：只做 INSERT ON CONFLICT DO NOTHING + 更新明细，不做重计算，
 *    保证 3 秒内返回 200（超时服务商会重推）
 * 3. 必须验签：回调地址公网可达，不验签等于让任何人伪造退信把状态改乱
 *
 * 事件映射（3.5 表）：
 *   delivered            → 明细 sent，ok_cnt 不动（已计数）
 *   bounce（硬退信）      → 明细 bounced，bounce_cnt+1，**不减 ok_cnt**
 *   complaint            → 明细 complained，complaint_cnt+1
 */
@RestController
@RequestMapping("/api/callback")
public class ProviderCallbackController {

    private static final Logger log = LoggerFactory.getLogger(ProviderCallbackController.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final RecipientWriter writer;
    private final BatchCounter counter;
    private final String callbackSecret;
    private final boolean enabled;

    public ProviderCallbackController(JdbcTemplate jdbc, RecipientWriter writer, BatchCounter counter,
                                      @Value("${mail.callback.secret:}") String callbackSecret,
                                      @Value("${mail.callback.enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.writer = writer;
        this.counter = counter;
        this.callbackSecret = callbackSecret == null ? "" : callbackSecret.trim();
        this.enabled = enabled;
    }

    /**
     * DirectMail 事件通知入口。
     *
     * 支持两种报文形态（按服务商实际报文适配，字段名做了兼容）：
     * - 单条：{eventType, status, errCode, errMsg, rcpt, msgId, endTime}
     * - 批量：{events: [...]}
     */
    @PostMapping("/provider")
    public Map<String, Object> providerEvent(@RequestBody(required = false) Map<String, Object> body,
                                             @RequestHeader(value = "X-Callback-Signature", required = false,
                                             defaultValue = "") String signature) {
        if (!enabled) {
            throw new com.mailops.demo.service.ApiException(503, "CALLBACK_DISABLED", "回调接口未启用");
        }
        // 验签：配置了密钥就必须带正确签名（生产必须配置）
        if (!callbackSecret.isEmpty() && !verifySignature(body, signature)) {
            log.warn("服务商回调验签失败，已拒绝");
            throw new com.mailops.demo.service.ApiException(401, "INVALID_SIGNATURE", "回调签名校验失败");
        }
        if (body == null || body.isEmpty()) {
            throw new com.mailops.demo.service.ApiException(422, "VALIDATION_FAILED", "回调报文为空");
        }

        List<Map<String, Object>> events = new ArrayList<>();
        Object eventsObj = body.get("events");
        if (eventsObj instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mm = (Map<String, Object>) m;
                    events.add(mm);
                }
            }
        } else {
            events.add(body);
        }

        int accepted = 0, duplicated = 0;
        java.util.List<String> rejected = new ArrayList<>();
        for (Map<String, Object> ev : events) {
            try {
                boolean dup = handleOne(ev);
                if (dup) duplicated++; else accepted++;
            } catch (com.mailops.demo.service.ApiException e) {
                // 报文本身不合法（如无法识别的事件类型）：收集后统一回报，
                // 不能让"校验失败"被当成成功吞掉——否则服务商以为推送成功
                rejected.add(e.getMessage());
                log.warn("回调事件被拒绝：{} — {}", e.getMessage(), safe(ev));
            } catch (Exception e) {
                // 单条处理异常不影响整批（服务商会重推，靠唯一索引去重）
                rejected.add("处理异常：" + e.getMessage());
                log.error("处理回调事件失败 event={}", safe(ev), e);
            }
        }

        // 全部被拒绝时按校验失败返回 422，让服务商知道报文有问题（而不是重推）
        if (accepted == 0 && duplicated == 0 && !rejected.isEmpty()) {
            throw new com.mailops.demo.service.ApiException(422, "VALIDATION_FAILED",
                    "回调报文校验失败：" + String.join("; ", rejected));
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("accepted", accepted);
        r.put("duplicate", duplicated > 0);
        r.put("count", events.size());
        if (!rejected.isEmpty()) r.put("rejected", rejected.size());
        return r;
    }

    /**
     * 处理单条事件。
     *
     * @return true 表示重复事件（已存在，未重复计数）
     */
    boolean handleOne(Map<String, Object> ev) {
        String provider = str(ev.get("provider"), "directmail");
        String msgId = str(ev.get("msgId"), str(ev.get("providerMsgId"), null));
        String eventType = normalizeEventType(str(ev.get("eventType"), str(ev.get("event"), null)),
                intOrNull(ev.get("status")));
        Instant eventTime = parseTime(str(ev.get("endTime"), str(ev.get("eventTime"), null)));
        // 去重口径：截断到分钟，避免服务商重推时毫秒抖动导致唯一索引失效
        Instant eventBucket = dedupBucket(eventTime);

        if (eventType == null) {
            throw new com.mailops.demo.service.ApiException(422, "VALIDATION_FAILED",
                    "无法识别的事件类型");
        }

        // 关联明细：优先用 provider_msg_id，回退到 rcpt 邮箱 + 最近未终结的批次
        Long recipientId = null;
        Long batchId = null;
        if (msgId != null) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, batch_id FROM mail_recipient WHERE provider_msg_id = ? LIMIT 1", msgId);
            if (!rows.isEmpty()) {
                recipientId = ((Number) rows.get(0).get("id")).longValue();
                batchId = ((Number) rows.get(0).get("batch_id")).longValue();
            }
        }
        String rcpt = str(ev.get("rcpt"), str(ev.get("to"), null));
        if (recipientId == null && rcpt != null) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT id, batch_id FROM mail_recipient WHERE email = ? " +
                "ORDER BY id DESC LIMIT 1", rcpt);
            if (!rows.isEmpty()) {
                recipientId = ((Number) rows.get(0).get("id")).longValue();
                batchId = ((Number) rows.get(0).get("batch_id")).longValue();
            }
        }

        String reason = truncate(str(ev.get("errMsg"), str(ev.get("reason"), null)), 128);

        // ① 先落库（幂等去重）；provider_msg_id 为空时不能去重，仍入库便于排查
        int inserted = 0;
        if (msgId == null) {
            inserted = jdbc.update(
                "INSERT INTO mail_provider_event (event_time, provider, event_type, batch_id, recipient_id, " +
                "email_hash, provider_msg_id, status_code, reason, raw_payload) " +
                "VALUES (?,?,?,?,?,?,NULL,?,?,?::jsonb)",
                Timestamp.from(eventBucket), provider, eventType, batchId, recipientId,
                rcpt == null ? null : sha256(Mask.email(rcpt)),
                intOrNull(ev.get("status")), reason, toJson(ev));
        } else {
            inserted = jdbc.update(
                "INSERT INTO mail_provider_event (event_time, provider, event_type, batch_id, recipient_id, " +
                "email_hash, provider_msg_id, status_code, reason, raw_payload) " +
                "VALUES (?,?,?,?,?,?,?,?,?,?::jsonb) " +
                "ON CONFLICT (provider, provider_msg_id, event_type, event_time) " +
                "WHERE provider_msg_id IS NOT NULL DO NOTHING",
                Timestamp.from(eventBucket), provider, eventType, batchId, recipientId,
                rcpt == null ? null : sha256(Mask.email(rcpt)),
                msgId, intOrNull(ev.get("status")), reason, toJson(ev));
        }

        if (inserted == 0 && msgId != null) {
            // 重复推送：已经处理过，直接返回，不重复计数
            return true;
        }

        // ② 再更新明细与计数
        if (recipientId != null) {
            writer.applyProviderEvent(recipientId, eventType, reason);
            if (batchId != null) {
                BatchCounter.Snapshot snap = switch (eventType) {
                    case "bounce" -> new BatchCounter.Snapshot(0, 0, 1, 0);
                    case "complaint" -> new BatchCounter.Snapshot(0, 0, 0, 1);
                    default -> new BatchCounter.Snapshot(0, 0, 0, 0);
                };
                if (!snap.empty()) counter.apply(batchId, snap);
            }
        } else {
            log.warn("回调事件无法关联明细：type={} msgId={} rcpt={}",
                    eventType, msgId, rcpt == null ? "-" : Mask.forLog(rcpt));
        }
        return false;
    }

    /**
     * 事件类型归一（3.5 映射表）：
     * DirectMail status: 0 成功 / 2 无效地址 / 3 收件方判垃圾 / 4 失败
     */
    public static String normalizeEventType(String raw, Integer status) {
        if (raw != null) {
            // 归一：去下划线/连字符/空格再小写，兼容 hard_bounce / HARD-BOUNCE / HardBounce
            String v = raw.trim().toLowerCase(Locale.ROOT)
                    .replace("_", "").replace("-", "").replace(" ", "");
            if (Set.of("delivered", "deliver", "success", "sent", "ok").contains(v)) return "delivered";
            if (Set.of("bounce", "bounced", "hardbounce", "softbounce", "undelivered").contains(v)) {
                return "bounce";
            }
            if (Set.of("complaint", "complained", "spam", "abuse").contains(v)) return "complaint";
            if (Set.of("unsubscribe", "unsubscribed").contains(v)) return "unsubscribe";
        }
        if (status != null) {
            return switch (status) {
                case 0 -> "delivered";
                case 2, 4 -> "bounce";
                case 3 -> "complaint";
                default -> null;
            };
        }
        return null;
    }

    /** 验签：HMAC-SHA256(报文规范串, secret) 与请求头比对（常量时间） */
    private boolean verifySignature(Map<String, Object> body, String signature) {
        if (signature == null || signature.isBlank()) return false;
        String canonical = body == null ? "" : body.entrySet().stream()
                .filter(e -> e.getValue() != null)
                .sorted(Map.Entry.comparingByKey())
                .map(e -> e.getKey() + "=" + e.getValue())
                .reduce((a, b) -> a + "&" + b).orElse("");
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    callbackSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal(canonical.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            String expected = Base64.getEncoder().encodeToString(out);
            if (expected.length() != signature.length()) return false;
            int diff = 0;
            for (int i = 0; i < expected.length(); i++) {
                diff |= expected.charAt(i) ^ signature.charAt(i);
            }
            return diff == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static Instant parseTime(String s) {
        if (s == null || s.isBlank()) return Instant.now();
        try {
            return LocalDateTime.parse(s.trim(), DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    .atZone(ZoneId.of("Asia/Shanghai")).toInstant();
        } catch (Exception ignored) {
        }
        try {
            return Instant.parse(s.trim());
        } catch (Exception ignored) {
        }
        try {
            // epoch 毫秒
            long ms = Long.parseLong(s.trim());
            return Instant.ofEpochMilli(ms);
        } catch (Exception ignored) {
        }
        return Instant.now();
    }

    /**
     * 事件时间去重归一：截断到分钟。
     *
     * 为什么必须截断：服务商重推时 endTime 可能带毫秒抖动（05:41:00 vs 05:41:00.312），
     * 唯一索引 (provider, msg_id, event_type, event_time) 就会各存一条，去重失效。
     * 截断到分钟意味着同一封在同一分钟内同类事件只记一次——对账足够，且不会误合并跨分钟的
     * 真实重复事件（软退信重试成功/失败会出现跨分钟，那种情况本就该分别记）。
     */
    static Instant dedupBucket(Instant t) {
        return t.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
    }

    private static String sha256(String s) {
        try {
            var md = java.security.MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String toJson(Object o) {
        try { return JSON.writeValueAsString(o); } catch (Exception e) { return "{}"; }
    }

    private static String safe(Map<String, Object> ev) {
        // 日志里不回显完整地址
        Map<String, Object> copy = new LinkedHashMap<>(ev);
        if (copy.containsKey("rcpt")) copy.put("rcpt", Mask.forLog(String.valueOf(copy.get("rcpt"))));
        if (copy.containsKey("to")) copy.put("to", Mask.forLog(String.valueOf(copy.get("to"))));
        return copy.toString();
    }

    private static String str(Object o, String def) {
        return o == null || o.toString().isBlank() ? def : o.toString();
    }

    private static Integer intOrNull(Object o) {
        if (o == null) return null;
        try { return Integer.valueOf(o.toString().trim()); } catch (Exception e) { return null; }
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}