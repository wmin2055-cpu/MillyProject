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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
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
 * 3. 必须验签且 **fail-closed**：回调地址公网可达，不验签等于让任何人伪造退信把状态改乱。
 *    密钥（mail.callback.secret / MAIL_CALLBACK_SECRET）未配置时**一律 401 拒绝**，
 *    不做"没配就跳过验签"的 fail-open（评审 B-1，口径与 M2-AC7 一致）。
 *
 * 签名口径（对外契约，见 docs/design/后端实现说明.md §6.9）：
 *   signature = Base64(HMAC-SHA256(secret, 原始请求体字节))，放在请求头 X-Callback-Signature。
 *   同时兼容小写 hex 形式（部分服务商只给 hex）。比较为常量时间。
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
        if (this.callbackSecret.isEmpty()) {
            log.warn("mail.callback.secret 未配置（MAIL_CALLBACK_SECRET）：服务商回调一律 401 拒绝（fail-closed）。"
                    + "接入真实服务商前必须配置密钥，否则送达/退信/投诉回执进不来");
        }
    }

    /** 验签密钥是否已配置（供 /api/health 让运维核对，不暴露密钥本身） */
    public boolean signatureConfigured() {
        return !callbackSecret.isEmpty() && enabled;
    }

    /**
     * DirectMail 事件通知入口。
     *
     * 支持两种报文形态（按服务商实际报文适配，字段名做了兼容）：
     * - 单条：{eventType, status, errCode, errMsg, rcpt, msgId, endTime}
     * - 批量：{events: [...]}
     *
     * 报文用 **原始字符串** 接收：签名必须覆盖原始字节，重新序列化 Map 会因字段顺序/空白
     * 与数字格式差异导致合法签名被判失败（评审 B-1 修复要点）。
     */
    @PostMapping("/provider")
    public Map<String, Object> providerEvent(@RequestBody(required = false) String rawBody,
                                             @RequestHeader(value = "X-Callback-Signature", required = false,
                                             defaultValue = "") String signature) {
        if (!enabled) {
            throw new com.mailops.demo.service.ApiException(503, "CALLBACK_DISABLED", "回调接口未启用");
        }
        // ① 验签 fail-closed：密钥未配置 = 不可能有合法签名 = 一律拒绝
        if (callbackSecret.isEmpty()) {
            log.warn("拒绝回调：mail.callback.secret 未配置，fail-closed");
            throw new com.mailops.demo.service.ApiException(401, "INVALID_SIGNATURE",
                    "回调签名校验失败（服务端未配置验签密钥，已拒绝）");
        }
        String body = rawBody == null ? "" : rawBody;
        if (!verifySignature(body, signature)) {
            log.warn("服务商回调验签失败，已拒绝（body 长度 {}）", body.length());
            throw new com.mailops.demo.service.ApiException(401, "INVALID_SIGNATURE", "回调签名校验失败");
        }

        Map<String, Object> parsed = parseBody(body);
        List<Map<String, Object>> events = new ArrayList<>();
        Object eventsObj = parsed.get("events");
        if (eventsObj instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof Map<?, ?> m) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mm = (Map<String, Object>) m;
                    events.add(mm);
                }
            }
        } else if (!parsed.isEmpty()) {
            events.add(parsed);
        }
        if (events.isEmpty()) {
            throw new com.mailops.demo.service.ApiException(422, "VALIDATION_FAILED", "回调报文为空");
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseBody(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try {
            Object o = JSON.readValue(raw, Object.class);
            return o instanceof Map ? (Map<String, Object>) o : Map.of();
        } catch (Exception e) {
            throw new com.mailops.demo.service.ApiException(422, "VALIDATION_FAILED", "回调报文不是合法 JSON");
        }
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

        if (eventType == null) {
            throw new com.mailops.demo.service.ApiException(422, "VALIDATION_FAILED",
                    "无法识别的事件类型");
        }

        // 关联明细：**只认 provider_msg_id**（评审 I-2）。
        // 旧实现 msgId 缺失时按 rcpt 邮箱 `ORDER BY id DESC LIMIT 1` 回退，
        // 会把回执算到"该邮箱最近一条明细"上——可能是别的批次、甚至已 bounced 的旧行，
        // 导致计数与明细互相矛盾。宁可拒绝让服务商重推，也不要猜错归属。
        String rcpt = str(ev.get("rcpt"), str(ev.get("to"), null));
        if (msgId == null) {
            throw new com.mailops.demo.service.ApiException(422, "VALIDATION_FAILED",
                    "回执缺少 msgId（provider_msg_id）：无法确定归属明细，拒绝处理以避免跨批错配");
        }
        Long recipientId = null;
        Long batchId = null;
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, batch_id FROM mail_recipient WHERE provider_msg_id = ? LIMIT 1", msgId);
        if (!rows.isEmpty()) {
            recipientId = ((Number) rows.get(0).get("id")).longValue();
            batchId = ((Number) rows.get(0).get("batch_id")).longValue();
        }

        String reason = truncate(str(ev.get("errMsg"), str(ev.get("reason"), null)), 128);

        // ① 先落库（幂等去重）。去重键是 (provider, provider_msg_id, event_type)——
        // 不含 event_time（评审 I-1）：服务商重推同一事件时时间戳可能落在不同分钟，
        // 带上时间戳就会各存一条、重复累加 bounce_cnt。event_time 退化为数据列。
        int inserted = jdbc.update(
            "INSERT INTO mail_provider_event (event_time, provider, event_type, batch_id, recipient_id, " +
            "email_hash, provider_msg_id, status_code, reason, raw_payload) " +
            "VALUES (?,?,?,?,?,?,?,?,?,?::jsonb) " +
            "ON CONFLICT (provider, provider_msg_id, event_type) " +
            "WHERE provider_msg_id IS NOT NULL DO NOTHING",
            Timestamp.from(eventTime), provider, eventType, batchId, recipientId,
            rcpt == null ? null : sha256(Mask.email(rcpt)),
            msgId, intOrNull(ev.get("status")), reason, toJson(ev));

        if (inserted == 0) {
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

    /**
     * 计算签名（对外契约的参照实现，测试与联调脚本都用它）。
     *
     * @return Base64(HMAC-SHA256(secret, rawBody))；secret 为空时返回 null
     */
    public static String computeSignature(String secret, String rawBody) {
        if (secret == null || secret.trim().isEmpty()) return null;
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    secret.trim().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal((rawBody == null ? "" : rawBody).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(out);
        } catch (Exception e) {
            return null;
        }
    }

    /** 同 {@link #computeSignature} 的 hex 形式（部分服务商只提供 hex） */
    public static String computeSignatureHex(String secret, String rawBody) {
        if (secret == null || secret.trim().isEmpty()) return null;
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(
                    secret.trim().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal((rawBody == null ? "" : rawBody).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : out) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 验签：对**原始请求体**做 HMAC-SHA256，与请求头比对（常量时间）。
     * 接受 Base64 与小写 hex 两种编码。
     */
    boolean verifySignature(String rawBody, String signature) {
        if (callbackSecret.isEmpty()) return false;              // fail-closed
        if (signature == null || signature.isBlank()) return false;
        String given = signature.trim();
        String b64 = computeSignature(callbackSecret, rawBody);
        String hex = computeSignatureHex(callbackSecret, rawBody);
        return constantTimeEquals(b64, given) || constantTimeEquals(hex, given);
    }

    private static boolean constantTimeEquals(String expected, String given) {
        if (expected == null || given == null) return false;
        // 长度不同直接返回 false；长度相同走常量时间比较，避免时序侧信道
        if (!MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                given.getBytes(StandardCharsets.UTF_8))) {
            return false;
        }
        return true;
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
     * 事件时间保留原值（不再截断到分钟）。
     *
     * 历史实现把 event_time 截断到分钟并纳入唯一键，用来抵消服务商重推的毫秒抖动。
     * 评审 I-1 之后去重键改成 (provider, provider_msg_id, event_type)，
     * event_time 只是数据列，截断反而丢失真实事件时间（对账时看不出准确时刻），因此保留原值。
     *
     * @deprecated 去重不再依赖时间，保留方法仅为兼容已有单测
     */
    @Deprecated
    static Instant dedupBucket(Instant t) {
        return t.truncatedTo(java.time.temporal.ChronoUnit.MINUTES);
    }

    private static String sha256(String s) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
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