package com.fourbanners.server.support;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Full server on a random loopback port against a dedicated PostgreSQL schema, with a frozen
 * game clock. All subclasses share one Spring context (and schema).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(IntegrationTestBase.ClockConfig.class)
public abstract class IntegrationTestBase {

    private static final String SCHEMA = TestDb.newSchema();
    private static final AtomicInteger USER_SEQ = new AtomicInteger();
    protected static final String PASSWORD = "correct-horse-battery";

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        for (Map.Entry<String, String> e : TestDb.properties(SCHEMA).entrySet()) {
            registry.add(e.getKey(), e::getValue);
        }
        registry.add("game.world-seed", () -> "424242");
        registry.add("game.battle.scheduler-enabled", () -> "false");
        registry.add("game.ai.scheduler-enabled", () -> "false");
        registry.add("game.auth.login-attempts-per-ip", () -> "100000");
        registry.add("game.auth.registrations-per-ip", () -> "100000");
        registry.add("game.auth.registrations-global", () -> "100000");
        registry.add("game.auth.login-failures-per-username", () -> "5");
    }

    @TestConfiguration
    static class ClockConfig {
        @Bean
        @Primary
        MutableClock testClock() {
            return new MutableClock(Instant.now().truncatedTo(ChronoUnit.SECONDS));
        }
    }

    @LocalServerPort
    protected int port;

    @Autowired
    protected MutableClock clock;

    @Autowired
    protected JdbcTemplate jdbc;

    protected ApiClient client() {
        return new ApiClient(port);
    }

    protected static String uniqueName(String prefix) {
        return prefix + "_" + Long.toString(System.nanoTime() % 1_000_000_000L, 36) + USER_SEQ.incrementAndGet();
    }

    /** A new registered, signed-in client. */
    protected ApiClient player(String prefix) {
        ApiClient c = client();
        c.register(uniqueName(prefix), PASSWORD);
        return c;
    }
}
