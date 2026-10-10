package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fourbanners.server.support.ApiClient;
import com.fourbanners.server.support.TestDb;

/**
 * Starts the real application twice against the same dedicated schema (real wall clock) to
 * prove that the world, accounts, sessions and balances survive a restart, and that a changed
 * balance file only applies after elapsed production was settled with the old rates.
 */
class RestartPersistenceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static String schema;

    @TempDir
    Path tmp;

    @BeforeAll
    static void createSchema() {
        schema = TestDb.newSchema();
    }

    @AfterAll
    static void dropSchema() {
        TestDb.dropSchema(schema);
    }

    private ConfigurableApplicationContext start(Path balance) {
        Map<String, Object> props = new HashMap<>(TestDb.properties(schema));
        props.put("server.port", "0");
        props.put("game.balance-path", balance.toString());
        props.put("spring.main.banner-mode", "off");
        // Command-line arguments outrank application.properties (builder default properties do not).
        String[] args = props.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        return new SpringApplicationBuilder(GameServerApplication.class).run(args);
    }

    private static int port(ConfigurableApplicationContext ctx) {
        return Integer.parseInt(ctx.getEnvironment().getProperty("local.server.port"));
    }

    private Path balanceWithLumberRate(double rate, String name) throws IOException {
        JsonNode node;
        try (InputStream in = getClass().getResourceAsStream("/balance-default.json")) {
            node = MAPPER.readTree(in);
        }
        ((ObjectNode) node.at("/buildings/LUMBERYARD")).put("baseProductionPerHour", rate);
        Path p = tmp.resolve(name);
        Files.writeString(p, MAPPER.writeValueAsString(node));
        return p;
    }

    @Test
    void stateSessionsAndOldRatesSurviveRestartWithChangedBalance() throws Exception {
        Path oldBalance = balanceWithLumberRate(60, "old.json");
        Path newBalance = balanceWithLumberRate(600, "new.json");

        String worldBefore;
        ApiClient c;
        long woodBefore;
        try (ConfigurableApplicationContext first = start(oldBalance)) {
            c = new ApiClient(port(first));
            c.register("restart_user", "restart-password-1");
            worldBefore = c.get("/api/world").body().get("cities").toString();
            JsonNode me = c.get("/api/me").body();
            woodBefore = me.at("/lands/0/wood").asLong();
            assertThat(me.at("/lands/0/production/wood").asDouble()).isEqualTo(60);
        }

        // Simulate one hour of offline time before the restart.
        rewindSettlement(3600);

        try (ConfigurableApplicationContext second = start(newBalance)) {
            ApiClient same = new ApiClient(port(second));
            // Same browser cookie jar, new server process.
            c.cookies().getCookieStore().getCookies()
                    .forEach(cookie -> same.cookies().getCookieStore().add(java.net.URI.create("http://127.0.0.1"), cookie));
            ApiClient.Response session = same.session();
            assertThat(session.body().get("authenticated").asBoolean()).as("session persisted across restart").isTrue();

            JsonNode me = same.get("/api/me").body();
            // The offline hour was credited at the old 60/h rate, not the new 600/h.
            assertThat((double) me.at("/lands/0/wood").asLong()).isCloseTo(woodBefore + 60, within(3.0));
            assertThat(me.at("/lands/0/production/wood").asDouble()).isEqualTo(600);
            assertThat(same.get("/api/world").body().get("cities").toString()).isEqualTo(worldBefore);
            assertThat(same.get("/api/catalog").body().at("/buildings/0/baseProductionPerHour").asDouble()).isEqualTo(600);
        }
    }

    @Test
    void invalidBalanceFilePreventsStartup() throws Exception {
        JsonNode node;
        try (InputStream in = getClass().getResourceAsStream("/balance-default.json")) {
            node = MAPPER.readTree(in);
        }
        ((ObjectNode) node).put("landCost", -5);
        Path bad = tmp.resolve("bad.json");
        Files.writeString(bad, MAPPER.writeValueAsString(node));
        assertThatThrownBy(() -> start(bad).close()).hasStackTraceContaining("landCost");
    }

    private static void rewindSettlement(long seconds) throws SQLException {
        try (Connection conn = TestDb.connect();
             PreparedStatement ps = conn.prepareStatement("UPDATE " + schema + ".player_state "
                     + "SET state = jsonb_set(state, '{settledAt}', to_jsonb(?::text))")) {
            ps.setString(1, Instant.now().minusSeconds(seconds).toString());
            assertThat(ps.executeUpdate()).isEqualTo(1);
        }
    }
}
