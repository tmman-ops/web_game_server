package com.fourbanners.server.auth;

import java.time.Clock;
import java.time.Duration;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.config.GameProperties;

/**
 * In-memory, bounded fixed-window throttling for login and registration (single instance).
 * Uses the wall clock, independent of the game clock. If the tracking table is full of
 * unexpired keys, new keys are rejected (fail closed) rather than growing without bound.
 */
@Component
public class AuthThrottle {

    private static final class Window {
        long start;
        int count;
        long expiresAt;
    }

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final GameProperties.Auth cfg;
    private final Clock wall = Clock.systemUTC();

    public AuthThrottle(GameProperties props) {
        this.cfg = props.auth();
    }

    public void checkLoginAllowed(String ip, String username) {
        consume("login-ip:" + ip, cfg.loginAttemptsPerIp(), cfg.loginIpWindow());
        if (username != null && peek("login-user:" + username.toLowerCase(), cfg.loginUsernameWindow())
                >= cfg.loginFailuresPerUsername()) {
            throw limited();
        }
    }

    public void recordLoginFailure(String username) {
        if (username != null) {
            increment("login-user:" + username.toLowerCase(), cfg.loginUsernameWindow());
        }
    }

    public void checkRegistrationAllowed(String ip) {
        consume("register-global", cfg.registrationsGlobal(), cfg.registrationWindow());
        consume("register-ip:" + ip, cfg.registrationsPerIp(), cfg.registrationWindow());
    }

    private void consume(String key, int limit, Duration window) {
        if (increment(key, window) > limit) {
            throw limited();
        }
    }

    private int peek(String key, Duration window) {
        Window w = windows.get(key);
        long now = wall.millis();
        if (w == null) {
            return 0;
        }
        synchronized (w) {
            return now >= w.start + window.toMillis() ? 0 : w.count;
        }
    }

    private int increment(String key, Duration window) {
        long now = wall.millis();
        Window w = windows.get(key);
        if (w == null) {
            if (windows.size() >= cfg.maxTrackedKeys()) {
                purgeExpired(now);
                if (windows.size() >= cfg.maxTrackedKeys()) {
                    throw limited();
                }
            }
            w = windows.computeIfAbsent(key, k -> new Window());
        }
        synchronized (w) {
            if (w.count == 0 || now >= w.start + window.toMillis()) {
                w.start = now;
                w.count = 0;
            }
            w.expiresAt = w.start + window.toMillis();
            return ++w.count;
        }
    }

    private void purgeExpired(long now) {
        for (Iterator<Window> it = windows.values().iterator(); it.hasNext(); ) {
            Window w = it.next();
            if (w.expiresAt <= now) {
                it.remove();
            }
        }
    }

    private static ApiException limited() {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", "Too many attempts. Please wait and try again later.");
    }
}
