package com.fourbanners.server.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Real PostgreSQL for integration tests. Each test context gets its own freshly created schema
 * (never the application's database/schema). Configure with TEST_DB_URL, TEST_DB_USERNAME and
 * TEST_DB_PASSWORD. Cleanup only removes schemas created by this process.
 */
public final class TestDb {

    public static final String URL = env("TEST_DB_URL", "jdbc:postgresql://127.0.0.1:5432/four_banners_test");
    public static final String USERNAME = env("TEST_DB_USERNAME", "game");
    public static final String PASSWORD = env("TEST_DB_PASSWORD", "");

    private TestDb() {
    }

    private static String env(String name, String fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : v;
    }

    /** Creates a new empty schema and returns its name. */
    public static String newSchema() {
        long now = System.currentTimeMillis() / 1000;
        String schema = "it_" + now + "_" + Integer.toHexString(ThreadLocalRandom.current().nextInt(0x100000, 0xFFFFFF));
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("CREATE SCHEMA " + schema);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> dropSchema(schema)));
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot prepare test schema on " + URL
                    + " (set TEST_DB_URL / TEST_DB_USERNAME / TEST_DB_PASSWORD): " + e.getMessage(), e);
        }
        return schema;
    }

    public static Connection connect() throws SQLException {
        return DriverManager.getConnection(URL, USERNAME, PASSWORD);
    }

    /** Spring properties pointing datasource and Flyway at the given schema. */
    public static Map<String, String> properties(String schema) {
        String sep = URL.contains("?") ? "&" : "?";
        return Map.of(
                "spring.datasource.url", URL + sep + "currentSchema=" + schema,
                "spring.datasource.username", USERNAME,
                "spring.datasource.password", PASSWORD,
                "spring.flyway.schemas", schema,
                "spring.flyway.default-schema", schema,
                "spring.datasource.hikari.maximum-pool-size", "5");
    }

    public static void dropSchema(String schema) {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        } catch (SQLException e) {
            // Best effort: never remove another process's test data as a fallback.
        }
    }
}
