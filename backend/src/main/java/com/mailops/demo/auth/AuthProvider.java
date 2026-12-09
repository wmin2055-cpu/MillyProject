package com.mailops.demo.auth;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 认证抽象（架构方案 5.2）：把"认证"与"授权"分开。
 *
 * 本期实现 {@link LocalPasswordAuthProvider}（独立账号密码 + 服务端会话）。
 * 客户 Q4 若最终选 SSO 或复用现有后台会话，只需新增一个实现类，业务代码不动。
 */
public interface AuthProvider {

    /** 会员会话 cookie 名（SSO 实现可换成自己的） */
    String cookieName();

    /**
     * 账号密码认证。
     *
     * @throws AuthException 认证失败（凭据错误 / 账号锁定 / 账号停用），消息可直接展示给用户
     */
    AuthResult authenticate(String username, String password, HttpServletRequest request);

    /** 从请求解析当前用户；无有效会话返回 null（由过滤器决定 401） */
    AuthenticatedUser resolveCurrentUser(HttpServletRequest request);

    /** 销毁会话（登出） */
    void invalidate(HttpServletRequest request);

    /** 滑动续期：每次有效请求后刷新 last_seen_at / expires_at */
    void touch(String sessionId);

    record AuthResult(AuthenticatedUser user, String sessionId, String csrfToken) {}
}
