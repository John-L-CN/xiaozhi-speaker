package com.tangbao.speaker.web;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Web 后台鉴权与内存会话：默认免密（pin 为空），开启密码后校验 Cookie 或 X-Admin-Pin。
 *
 * <p>纯 Java 实现（不使用 java.util.Base64），兼容 Android 4.4 与 JVM 单元测试。
 */
public final class WebAuth {

    public static final String COOKIE_NAME = "xz_session";
    private static final long SESSION_TTL_MS = 7L * 24L * 3600L * 1000L;
    private static final int MAX_FAILS = 5;
    private static final long LOCKOUT_MS = 10_000L;

    private final SecureRandom rng = new SecureRandom();
    private final ConcurrentHashMap<String, Long> sessions = new ConcurrentHashMap<String, Long>();

    private volatile String pin = "";
    private int failCount;
    private long lockUntilMs;

    public synchronized void setPin(String nextPin) {
        String p = nextPin == null ? "" : nextPin.trim();
        if (!p.equals(this.pin)) {
            this.pin = p;
            sessions.clear();
            failCount = 0;
            lockUntilMs = 0L;
        }
    }

    public String getPin() {
        return pin;
    }

    public boolean isAuthRequired() {
        String p = pin;
        return p != null && p.length() > 0;
    }

    /** 静态资源与登录探针始终放行，其余 /api/* 在开启密码后需登录态。 */
    public boolean isPublicPath(String path) {
        if (path == null || !path.startsWith("/api/")) {
            return true;
        }
        return "/api/auth/status".equals(path)
                || "/api/auth/login".equals(path)
                || "/api/auth/logout".equals(path);
    }

    public boolean isAuthorized(HttpServer.Request req) {
        if (!isAuthRequired()) {
            return true;
        }
        if (req == null) {
            return false;
        }
        String hdrPin = req.header("x-admin-pin");
        if (hdrPin.length() > 0 && constantTimeEquals(pin, hdrPin)) {
            return true;
        }
        String token = req.cookie(COOKIE_NAME);
        if (token.length() == 0) {
            return false;
        }
        Long exp = sessions.get(token);
        if (exp == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (exp < now) {
            sessions.remove(token);
            return false;
        }
        return true;
    }

    public static final class LoginResult {
        public final boolean ok;
        public final boolean locked;
        public final long retryAfterSec;
        public final String token;

        LoginResult(boolean ok, boolean locked, long retryAfterSec, String token) {
            this.ok = ok;
            this.locked = locked;
            this.retryAfterSec = retryAfterSec;
            this.token = token;
        }
    }

    public synchronized LoginResult login(String inputPin) {
        if (!isAuthRequired()) {
            return new LoginResult(true, false, 0, issueToken());
        }
        long now = System.currentTimeMillis();
        if (lockUntilMs > now) {
            long sec = Math.max(1L, (lockUntilMs - now + 999L) / 1000L);
            return new LoginResult(false, true, sec, "");
        }
        String candidate = inputPin == null ? "" : inputPin;
        if (constantTimeEquals(pin, candidate)) {
            failCount = 0;
            lockUntilMs = 0L;
            return new LoginResult(true, false, 0, issueToken());
        }
        failCount++;
        if (failCount >= MAX_FAILS) {
            failCount = 0;
            lockUntilMs = now + LOCKOUT_MS;
        }
        return new LoginResult(false, false, 0, "");
    }

    public void logout(HttpServer.Request req) {
        if (req == null) {
            return;
        }
        String token = req.cookie(COOKIE_NAME);
        if (token.length() > 0) {
            sessions.remove(token);
        }
    }

    public String buildSetCookie(String token) {
        return COOKIE_NAME + "=" + token + "; Path=/; HttpOnly; SameSite=Lax; Max-Age="
                + (SESSION_TTL_MS / 1000L);
    }

    public String buildClearCookie() {
        return COOKIE_NAME + "=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0";
    }

    private String issueToken() {
        pruneExpired();
        byte[] bytes = new byte[24];
        rng.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        String token = sb.toString();
        sessions.put(token, System.currentTimeMillis() + SESSION_TTL_MS);
        return token;
    }

    private void pruneExpired() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Long>> it = sessions.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            if (e.getValue() < now) {
                it.remove();
            }
        }
    }

    static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        try {
            return MessageDigest.isEqual(a.getBytes("UTF-8"), b.getBytes("UTF-8"));
        } catch (Exception e) {
            return a.equals(b);
        }
    }
}
