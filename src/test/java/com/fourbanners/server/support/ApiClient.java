package com.fourbanners.server.support;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** A browser-like client: keeps cookies, sends the CSRF header on mutations. */
public class ApiClient {

    public record Response(int status, JsonNode body, HttpResponse<String> raw) {
        public String code() {
            return body == null ? null : body.path("code").asText(null);
        }

        public List<String> setCookies() {
            return raw.headers().allValues("set-cookie");
        }
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final String base;
    private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
    private final HttpClient http;
    private String csrf;

    public ApiClient(int port) {
        this.base = "http://127.0.0.1:" + port;
        this.http = HttpClient.newBuilder().cookieHandler(cookies).build();
    }

    public String csrf() {
        return csrf;
    }

    public void setCsrf(String token) {
        this.csrf = token;
    }

    public CookieManager cookies() {
        return cookies;
    }

    /** GET /api/session and remember the returned CSRF token. */
    public Response session() {
        Response r = get("/api/session");
        csrf = r.body().path("csrfToken").asText(null);
        return r;
    }

    public Response get(String path) {
        return send(HttpRequest.newBuilder(URI.create(base + path)).GET());
    }

    public Response post(String path, Object body) {
        return post(path, body, true);
    }

    public Response post(String path, Object body, boolean withCsrf) {
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body == null ? "" : MAPPER.writeValueAsString(body)));
            if (withCsrf && csrf != null) {
                b.header("X-CSRF-TOKEN", csrf);
            }
            Response r = send(b);
            if (r.status() == 200 && r.body() != null && r.body().has("csrfToken")) {
                csrf = r.body().get("csrfToken").asText();
            }
            return r;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Registers (fetching a CSRF token first) and asserts success. */
    public JsonNode register(String username, String password) {
        session();
        Response r = post("/api/auth/register", Map.of("username", username, "password", password));
        if (r.status() != 200) {
            throw new AssertionError("register failed: " + r.status() + " " + r.body());
        }
        return r.body();
    }

    private Response send(HttpRequest.Builder b) {
        try {
            HttpResponse<String> res = http.send(b.build(), HttpResponse.BodyHandlers.ofString());
            JsonNode body = res.body() == null || res.body().isBlank() ? null : MAPPER.readTree(res.body());
            return new Response(res.statusCode(), body, res);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
