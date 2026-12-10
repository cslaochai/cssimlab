package com.cs.simlab.web;

import com.cs.simlab.common.http.CallResult;
import com.cs.simlab.common.http.JsonHttp;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * chaipay 运营台会话：仿真器要调 {@code /api/payments}、{@code /api/settlements/run}
 * 这类运营台接口，必须带 JWT。
 *
 * <p>2026-12 平台加了认证权限体系后，运营台接口不再匿名可用，旧的直调会全量 401。
 * 这里用体验账号走一次登录拿令牌，按 expiresIn 缓存，401 时由调用方作废重登。
 * 体验账号一键登录只跳图形验证码，口令仍由平台校验。
 */
final class ChaipayConsoleSession {

    private final JsonHttp http;
    private final String username;
    private final String password;

    private volatile String token;
    /** 令牌到期时刻（epoch 毫秒）。 */
    private volatile long expiresAt;

    ChaipayConsoleSession(JsonHttp http, String username, String password) {
        this.http = http;
        this.username = username;
        this.password = password;
    }

    String username() {
        return username;
    }

    /** 取可用令牌，快到期就先续。 */
    synchronized String token() {
        if (token != null && System.currentTimeMillis() < expiresAt - 60_000L) {
            return token;
        }
        return login();
    }

    /** 被 401 拒过：作废当前令牌，下次调用重新登录。 */
    synchronized void invalidate() {
        token = null;
        expiresAt = 0L;
    }

    private String login() {
        ObjectNode body = http.mapper().createObjectNode();
        body.put("username", username);
        body.put("password", password);
        // 体验账号一键登录：跳过图形验证码，口令照校验
        body.put("demo", true);

        CallResult resp = http.post("/api/auth/login", null, body.toString());
        if (!resp.transportOk()) {
            throw new IllegalStateException("chaipay 连不上：" + resp.message());
        }
        if (resp.bizCode() != 200) {
            throw new IllegalStateException("chaipay 登录被拒：" + resp.message());
        }
        String fresh = resp.data().path("token").asText("");
        if (fresh.isBlank()) {
            throw new IllegalStateException("chaipay 登录未返回令牌");
        }
        long ttl = resp.data().path("expiresIn").asLong(3600L);
        token = fresh;
        expiresAt = System.currentTimeMillis() + ttl * 1000L;
        return fresh;
    }
}