package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fourbanners.server.support.ApiClient;
import com.fourbanners.server.support.IntegrationTestBase;

class AuthApiTest extends IntegrationTestBase {

    @Test
    void sessionIssuesUsableCsrfTokenAndRegistrationRequiresIt() {
        ApiClient c = client();
        ApiClient.Response s = c.session();
        assertThat(s.status()).isEqualTo(200);
        assertThat(s.body().get("authenticated").asBoolean()).isFalse();
        assertThat(s.body().get("user").isNull()).isTrue();
        assertThat(c.csrf()).isNotBlank();
        String cookie = String.join("\n", s.setCookies());
        assertThat(cookie).contains("FB_SESSION=").containsIgnoringCase("HttpOnly").containsIgnoringCase("SameSite=Lax");

        String name = uniqueName("auth");
        Map<String, String> creds = Map.of("username", name, "password", PASSWORD);

        ApiClient.Response noToken = c.post("/api/auth/register", creds, false);
        assertThat(noToken.status()).isEqualTo(403);
        assertThat(noToken.code()).isEqualTo("CSRF_INVALID");

        String anonymousToken = c.csrf();
        c.setCsrf("forged-token");
        ApiClient.Response badToken = c.post("/api/auth/register", creds);
        assertThat(badToken.code()).isEqualTo("CSRF_INVALID");
        c.setCsrf(anonymousToken);

        ApiClient.Response ok = c.post("/api/auth/register", creds);
        assertThat(ok.status()).isEqualTo(200);
        assertThat(ok.body().get("authenticated").asBoolean()).isTrue();
        assertThat(ok.body().at("/user/username").asText()).isEqualTo(name);
        assertThat(ok.body().get("csrfToken").asText()).isNotEqualTo(anonymousToken);

        ApiClient.Response session = c.session();
        assertThat(session.body().get("authenticated").asBoolean()).isTrue();
        assertThat(session.body().get("csrfToken").asText()).isEqualTo(ok.body().get("csrfToken").asText());

        // The pre-login token no longer authorizes mutations.
        c.setCsrf(anonymousToken);
        assertThat(c.post("/api/auth/logout", null).code()).isEqualTo("CSRF_INVALID");
        c.session();
        assertThat(c.post("/api/auth/logout", null).body().get("ok").asBoolean()).isTrue();
        assertThat(c.session().body().get("authenticated").asBoolean()).isFalse();
        assertThat(c.get("/api/me").status()).isEqualTo(401);

        ApiClient.Response login = c.post("/api/auth/login", creds);
        assertThat(login.status()).isEqualTo(200);
        assertThat(login.body().at("/user/username").asText()).isEqualTo(name);
        assertThat(c.get("/api/me").status()).isEqualTo(200);
    }

    @Test
    void loginFailuresAreGenericAndThrottled() {
        ApiClient owner = client();
        String name = uniqueName("thr");
        owner.register(name, PASSWORD);

        ApiClient c = client();
        c.session();
        ApiClient.Response wrongPassword = c.post("/api/auth/login", Map.of("username", name, "password", "wrong-password-123"));
        ApiClient.Response unknownUser = c.post("/api/auth/login", Map.of("username", uniqueName("nobody"), "password", PASSWORD));
        assertThat(wrongPassword.status()).isEqualTo(401);
        assertThat(unknownUser.status()).isEqualTo(401);
        assertThat(wrongPassword.body()).isEqualTo(unknownUser.body());
        assertThat(wrongPassword.code()).isEqualTo("INVALID_CREDENTIALS");

        // Test config allows 5 failures per username per window; afterwards even the right password is refused.
        for (int i = 0; i < 4; i++) {
            c.post("/api/auth/login", Map.of("username", name, "password", "wrong-password-123"));
        }
        ApiClient.Response limited = c.post("/api/auth/login", Map.of("username", name, "password", PASSWORD));
        assertThat(limited.status()).isEqualTo(429);
        assertThat(limited.code()).isEqualTo("RATE_LIMITED");
    }

    @Test
    void registrationValidatesInputAndRejectsDuplicates() {
        ApiClient c = client();
        c.session();
        assertThat(c.post("/api/auth/register", Map.of("username", "ab", "password", PASSWORD)).code())
                .isEqualTo("INVALID_USERNAME");
        assertThat(c.post("/api/auth/register", Map.of("username", "bad name!", "password", PASSWORD)).code())
                .isEqualTo("INVALID_USERNAME");
        assertThat(c.post("/api/auth/register", Map.of("username", uniqueName("pw"), "password", "short")).code())
                .isEqualTo("INVALID_PASSWORD");
        assertThat(c.post("/api/auth/register", Map.of("username", uniqueName("pw"), "password", "x".repeat(129))).code())
                .isEqualTo("INVALID_PASSWORD");

        String name = uniqueName("dup");
        client().register(name, PASSWORD);
        ApiClient.Response dup = c.post("/api/auth/register", Map.of("username", name.toUpperCase(), "password", PASSWORD));
        assertThat(dup.status()).isEqualTo(409);
        assertThat(dup.code()).isEqualTo("USERNAME_TAKEN");

        // 128-character passwords are fully significant (no bcrypt-style truncation).
        String longPw = "p".repeat(127) + "1";
        String longName = uniqueName("long");
        client().register(longName, longPw);
        ApiClient other = client();
        other.session();
        assertThat(other.post("/api/auth/login", Map.of("username", longName, "password", "p".repeat(127) + "2")).status())
                .isEqualTo(401);
        assertThat(other.post("/api/auth/login", Map.of("username", longName, "password", longPw)).status()).isEqualTo(200);
    }

    @Test
    void anonymousCallersSeePublicDataOnlyAndErrorsAreSanitized() {
        ApiClient c = client();
        assertThat(c.get("/api/health").body().get("status").asText()).isEqualTo("UP");
        assertThat(c.get("/api/world").status()).isEqualTo(200);
        assertThat(c.get("/api/catalog").status()).isEqualTo(200);
        ApiClient.Response me = c.get("/api/me");
        assertThat(me.status()).isEqualTo(401);
        assertThat(me.code()).isEqualTo("UNAUTHENTICATED");

        ApiClient p = player("err");
        ApiClient.Response malformed = p.post("/api/lands", java.util.List.of(1, 2));
        assertThat(malformed.status()).isEqualTo(400);
        assertThat(malformed.code()).isEqualTo("MALFORMED_REQUEST");
        assertThat(malformed.raw().body()).doesNotContain("Exception").doesNotContain("at com.");
        ApiClient.Response missing = p.get("/api/does-not-exist");
        assertThat(missing.status()).isEqualTo(404);
        JsonNode body = missing.body();
        assertThat(body.fieldNames()).toIterable().containsExactlyInAnyOrder("code", "message");
    }
}
