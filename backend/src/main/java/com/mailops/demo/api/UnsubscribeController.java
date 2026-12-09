package com.mailops.demo.api;

import com.mailops.demo.mail.Mask;
import com.mailops.demo.service.Personalizer;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 退订闭环（架构方案 9.4 / 5.4，M7）。
 *
 * 匿名可达，靠 HMAC 签名 token 保护：
 * token = HMAC-SHA256(userId:batchId, secret)，篡改 u 或 b 参数 → 验签失败 → "链接无效"，
 * 且不修改任何用户退订状态（M4-AC5）。
 *
 * 退订后写 demo_users.unsubscribed = true（真实项目写用户中心），
 * 之后所有批次默认排除该用户，且页面不提供绕过开关（M7-3）。
 */
@RestController
@RequestMapping("/api/unsubscribe")
public class UnsubscribeController {

    private final Personalizer personalizer;
    private final JdbcTemplate jdbc;

    public UnsubscribeController(Personalizer personalizer, JdbcTemplate jdbc) {
        this.personalizer = personalizer;
        this.jdbc = jdbc;
    }

    /** 退订确认页（HTML）。URL 形如 /api/unsubscribe?u=<userId>&b=<batchId>&token=<sign> */
    @GetMapping(produces = MediaType.TEXT_HTML_VALUE)
    public String page(@RequestParam(required = false) Long u,
                       @RequestParam(required = false) Long b,
                       @RequestParam(required = false) String token) {
        if (u == null || b == null || !personalizer.verifyToken(token, u, b)) {
            return html("链接无效", "该退订链接已失效或被篡改，请从最新一封邮件中点击退订。", null, null, null, null);
        }
        String email = lookupEmail(u);
        if (email == null) {
            return html("链接无效", "未找到对应用户。", null, null, null, null);
        }
        boolean already = isUnsubscribed(u);
        return html("确认退订",
                already ? "该邮箱已完成退订，不会再收到营销邮件。" : "确认后，该邮箱将不再收到营销邮件。",
                Mask.email(email), u, b, token);
    }

    /** 退订提交（表单或 JSON 均可）。幂等：重复退订返回 ok。 */
    @PostMapping
    public Map<String, Object> submit(@RequestParam(required = false) Long u,
                                      @RequestParam(required = false) Long b,
                                      @RequestParam(required = false) String token,
                                      @RequestBody(required = false) Map<String, Object> body) {
        Long userId = u != null ? u : asLong(body == null ? null : body.get("u"));
        Long batchId = b != null ? b : asLong(body == null ? null : body.get("b"));
        String sign = token != null ? token : (body == null ? null : str(body.get("token")));

        if (userId == null || batchId == null || !personalizer.verifyToken(sign, userId, batchId)) {
            throw new com.mailops.demo.service.ApiException(400, "INVALID_TOKEN",
                    "链接无效：签名校验失败");
        }
        String email = lookupEmail(userId);
        if (email == null) {
            throw new com.mailops.demo.service.ApiException(400, "INVALID_TOKEN", "链接无效：用户不存在");
        }

        jdbc.update("UPDATE demo_users SET unsubscribed = TRUE WHERE id = ?", userId);

        // 令牌留痕（mail_unsub_token 记录"哪封邮件带来的退订"）
        try {
            jdbc.update(
                "INSERT INTO mail_unsub_token (token, user_id, batch_id, used_at) VALUES (?,?,?,now()) " +
                "ON CONFLICT (token) DO UPDATE SET used_at = now()",
                sign, userId, batchId);
        } catch (Exception ignored) {
            // 留痕失败不影响退订本身
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("ok", true);
        r.put("email", Mask.email(email));
        r.put("message", "退订成功，10 分钟内生效");
        return r;
    }

    private String lookupEmail(long userId) {
        List<String> rows = jdbc.queryForList(
            "SELECT email FROM demo_users WHERE id = ?", String.class, userId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private boolean isUnsubscribed(long userId) {
        Boolean v = jdbc.queryForObject(
            "SELECT unsubscribed FROM demo_users WHERE id = ?", Boolean.class, userId);
        return Boolean.TRUE.equals(v);
    }

    private String html(String title, String message, String maskedEmail, Long u, Long b, String token) {
        String form = "";
        if (u != null && b != null && token != null) {
            form = """
                <form method="post" action="/api/unsubscribe?u=%d&b=%d&token=%s">
                  <button type="submit">确认退订</button>
                </form>
                """.formatted(u, b, escape(token));
        }
        String mailLine = maskedEmail == null ? "" :
                "<p class=\"mail\">邮箱：" + escape(maskedEmail) + "</p>";
        String auto = (u != null && b != null && token != null && !message.contains("已完成"))
                ? """
                  <script>
                  fetch('/api/unsubscribe', {method:'POST', headers:{'Content-Type':'application/json'},
                    body: JSON.stringify({u:%d, b:%d, token:%s})})
                    .then(function(){ document.getElementById('done').style.display='block';
                                      document.getElementById('form').style.display='none'; });
                  </script>
                  """.formatted(u, b, jsonStr(token))
                : "";

        return """
            <!DOCTYPE html><html lang="zh-CN"><head><meta charset="utf-8">
            <meta name="viewport" content="width=device-width,initial-scale=1">
            <title>%s · 退订</title>
            <style>
              body{margin:0;font-family:-apple-system,"PingFang SC","Microsoft YaHei",sans-serif;
                   background:#f5f6f8;display:flex;align-items:center;justify-content:center;min-height:100vh}
              .card{background:#fff;max-width:420px;width:calc(100%% - 40px);padding:32px 28px;
                    border-radius:10px;box-shadow:0 2px 12px rgba(0,0,0,.06)}
              h1{font-size:20px;margin:0 0 14px;color:#1f2329}
              p{font-size:14px;line-height:1.7;color:#4a5058;margin:8px 0}
              .mail{color:#1f2329;font-weight:600}
              button{width:100%%;margin-top:20px;padding:11px 0;font-size:15px;color:#fff;
                     background:#2f6df6;border:0;border-radius:6px;cursor:pointer}
              button:hover{background:#2559d0}
              .muted{font-size:12px;color:#8a919c;margin-top:18px}
            </style></head><body><div class="card">
              <h1>%s</h1>%s<p>%s</p>
              <div id="form">%s</div>
              <div id="done" style="display:none"><p class="mail">已退订成功</p></div>
              <p class="muted">此操作无需登录，链接长期有效。</p>
            </div>%s</body></html>
            """.formatted(escape(title), escape(title), mailLine, escape(message), form, auto);
    }

    private static String escape(String s) {
        return Personalizer.escapeHtml(s);
    }

    private static String jsonStr(String s) {
        return "\"" + (s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"")) + "\"";
    }

    private static String str(Object o) {
        return o == null ? null : o.toString();
    }

    private static Long asLong(Object o) {
        if (o == null) return null;
        try { return Long.valueOf(o.toString().trim()); } catch (Exception e) { return null; }
    }
}