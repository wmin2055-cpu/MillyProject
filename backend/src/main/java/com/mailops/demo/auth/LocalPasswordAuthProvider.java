package com.mailops.demo.auth;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Component;

import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * 本期认证实现：独立账号密码 + 服务端会话（架构方案 5.1/5.2）。
 *
 * - 密码 BCrypt 比对（禁止明文 / MD5 / SHA1）
 * - 会话存 ops_session，支持"30 分钟无操作失效"（滑动续期）与强制下线（删会话行）
 * - 连续失败 5 次锁 10 分钟（ops_user.failed_count / locked_until）
 * - 登录失败提示统一为"账号或密码错误"，不暴露账号是否存在
 */
@Component
public class LocalPasswordAuthProvider implements AuthProvider {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final org.slf4j.Logger log =
            org.slf4j.LoggerFactory.getLogger(LocalPasswordAuthProvider.class);

    private final JdbcTemplate jdbc;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    private final int timeoutMinutes;
    private final int maxFailed;
    private final int lockMinutes;
    private final String cookieName;

    public LocalPasswordAuthProvider(
            JdbcTemplate jdbc,
            @Value("${auth.session-timeout-minutes:30}") int timeoutMinutes,
            @Value("${auth.max-failed-attempts:5}") int maxFailed,
            @Value("${auth.lock-minutes:10}") int lockMinutes,
            @Value("${auth.cookie-name:MOPSESSION}") String cookieName) {
        this.jdbc = jdbc;
        this.timeoutMinutes = timeoutMinutes;
        this.maxFailed = maxFailed;
        this.lockMinutes = lockMinutes;
        this.cookieName = cookieName;
    }

    @Override
    public String cookieName() {
        return cookieName;
    }

    @Override
    public AuthResult authenticate(String username, String password, HttpServletRequest request) {
        String u = username == null ? "" : username.trim();
        if (u.isEmpty() || password == null || password.isEmpty()) {
            throw new AuthException("账号或密码错误");
        }

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT id, username, password_hash, display_name, role, enabled, failed_count, " +
            "locked_until, COALESCE(locked_until > now(), false) AS locked " +
            "FROM ops_user WHERE username = ?", u);

        if (rows.isEmpty()) {
            // 账号不存在也返回同一句提示，不暴露账号是否存在
            throw new AuthException("账号或密码错误");
        }

        Map<String, Object> row = rows.get(0);
        long userId = ((Number) row.get("id")).longValue();

        if (Boolean.FALSE.equals(row.get("enabled"))) {
            throw new AuthException("账号已停用，请联系管理员");
        }
        if (Boolean.TRUE.equals(row.get("locked"))) {
            throw new AuthException("登录失败次数过多，账号已锁定，请稍后再试", 423, "ACCOUNT_LOCKED");
        }

        String hash = (String) row.get("password_hash");
        if (hash == null || !encoder.matches(password, hash)) {
            registerFailure(userId, ((Number) row.get("failed_count")).intValue());
            throw new AuthException("账号或密码错误");
        }

        // 成功后清零失败计数
        jdbc.update("UPDATE ops_user SET failed_count = 0, locked_until = NULL, last_login_at = now() WHERE id = ?",
                userId);

        String sessionId = newSessionId();
        String csrf = newSessionId();
        Instant expires = Instant.now().plus(timeoutMinutes, ChronoUnit.MINUTES);
        jdbc.update(
            "INSERT INTO ops_session (id, user_id, csrf_token, created_at, last_seen_at, expires_at, client_ip, user_agent) " +
            "VALUES (?,?,?,now(),now(),?,?,?)",
            sessionId, userId, csrf, Timestamp.from(expires),
            clientIp(request), truncate(userAgent(request), 255));

        Role role = Role.of((String) row.get("role"));
        AuthenticatedUser user = new AuthenticatedUser(
                userId, (String) row.get("username"), (String) row.get("display_name"),
                role, timeoutMinutes * 60L);
        log.info("登录成功 user={} role={}", u, role.code());
        return new AuthResult(user, sessionId, csrf);
    }

    /** 连续失败累加，达到阈值即锁定。 */
    private void registerFailure(long userId, int currentFailed) {
        int next = currentFailed + 1;
        if (next >= maxFailed) {
            jdbc.update("UPDATE ops_user SET failed_count = ?, locked_until = now() + (? || ' minutes')::interval " +
                        "WHERE id = ?", next, lockMinutes, userId);
            log.warn("账号连续登录失败 {} 次，已锁定 {} 分钟", next, lockMinutes);
        } else {
            jdbc.update("UPDATE ops_user SET failed_count = ? WHERE id = ?", next, userId);
        }
    }

    @Override
    public AuthenticatedUser resolveCurrentUser(HttpServletRequest request) {
        String sessionId = readSessionCookie(request);
        if (sessionId == null) return null;

        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT s.id AS sid, s.expires_at, u.id, u.username, u.display_name, u.role, u.enabled, " +
            "       COALESCE(s.expires_at > now(), false) AS alive " +
            "FROM ops_session s JOIN ops_user u ON u.id = s.user_id WHERE s.id = ?", sessionId);

        if (rows.isEmpty()) return null;
        Map<String, Object> row = rows.get(0);
        if (!Boolean.TRUE.equals(row.get("alive")) || Boolean.FALSE.equals(row.get("enabled"))) {
            // 过期或账号停用：删掉会话行，下次直接 401
            jdbc.update("DELETE FROM ops_session WHERE id = ?", sessionId);
            return null;
        }
        return new AuthenticatedUser(
                ((Number) row.get("id")).longValue(),
                (String) row.get("username"),
                (String) row.get("display_name"),
                Role.of((String) row.get("role")),
                secondsLeft(row.get("expires_at")));
    }

    @Override
    public void invalidate(HttpServletRequest request) {
        String sessionId = readSessionCookie(request);
        if (sessionId != null) {
            jdbc.update("DELETE FROM ops_session WHERE id = ?", sessionId);
        }
    }

    @Override
    public void touch(String sessionId) {
        if (sessionId == null) return;
        jdbc.update(
            "UPDATE ops_session SET last_seen_at = now(), " +
            "expires_at = now() + (? || ' minutes')::interval WHERE id = ?",
            timeoutMinutes, sessionId);
    }

    /** 从 Cookie 里读会话 ID；同时兼容 Authorization: Bearer（便于接口测试） */
    public String readSessionCookie(HttpServletRequest request) {
        if (request == null) return null;
        if (request.getCookies() != null) {
            for (Cookie c : request.getCookies()) {
                if (cookieName.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                    return c.getValue();
                }
            }
        }
        String auth = request.getHeader("Authorization");
        if (auth != null && auth.startsWith("Bearer ")) {
            String v = auth.substring(7).trim();
            if (!v.isEmpty()) return v;
        }
        return null;
    }

    /** 供过滤器写 Cookie 用：HttpOnly + SameSite=Lax（iframe 同源自动携带） */
    public Cookie buildCookie(String sessionId, boolean secure) {
        Cookie c = new Cookie(cookieName, sessionId);
        c.setHttpOnly(true);
        c.setPath("/");
        c.setSecure(secure);
        c.setMaxAge(timeoutMinutes * 60);
        c.setAttribute("SameSite", "Lax");
        return c;
    }

    public Cookie clearCookie(boolean secure) {
        Cookie c = new Cookie(cookieName, "");
        c.setHttpOnly(true);
        c.setPath("/");
        c.setSecure(secure);
        c.setMaxAge(0);
        c.setAttribute("SameSite", "Lax");
        return c;
    }

    private static String newSessionId() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    private static long secondsLeft(Object expiresAt) {
        if (expiresAt == null) return 0;
        Instant e = ((Timestamp) expiresAt).toInstant();
        return Math.max(0, ChronoUnit.SECONDS.between(Instant.now(), e));
    }

    private static String clientIp(HttpServletRequest req) {
        if (req == null) return null;
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) return truncate(xff.split(",")[0].trim(), 64);
        return truncate(req.getRemoteAddr(), 64);
    }

    private static String userAgent(HttpServletRequest req) {
        if (req == null) return null;
        String ua = req.getHeader("User-Agent");
        return ua == null ? "" : ua;
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() <= max ? s : s.substring(0, max);
    }
}