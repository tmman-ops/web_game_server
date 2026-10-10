package com.fourbanners.server.balance;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fourbanners.server.config.GameProperties;
import com.fourbanners.server.economy.PlayerState;
import com.fourbanners.server.economy.PlayerStateStore;
import com.fourbanners.server.economy.Production;
import com.fourbanners.server.world.WorldService;

/**
 * Loads the startup balance and reconciles it with the persisted effective balance.
 *
 * <p>If the configured balance differs from the one stored in {@code balance_state}, every
 * player is first settled up to "now" with the stored (old) balance, then the new balance is
 * stored, all in one transaction before the server handles requests. Elapsed offline time is
 * therefore never credited at rates that were not in effect.
 */
@Service
public class BalanceService {

    private static final Logger log = LoggerFactory.getLogger(BalanceService.class);

    static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .build();

    private final Balance current;

    public BalanceService(GameProperties props, JdbcTemplate jdbc, TransactionTemplate tx, Clock clock,
                          WorldService world, PlayerStateStore store) {
        Balance configured = loadConfigured(props.balancePath());
        tx.executeWithoutResult(status -> reconcile(configured, jdbc, clock, world, store));
        this.current = configured;
    }

    public Balance current() {
        return current;
    }

    static Balance loadConfigured(String path) {
        try {
            Balance b;
            if (path == null || path.isBlank()) {
                try (InputStream in = new ClassPathResource("balance-default.json").getInputStream()) {
                    b = STRICT.readValue(in, Balance.class);
                }
                log.info("Using bundled default balance (set GAME_BALANCE_PATH to override)");
            } else {
                Path p = Path.of(path.trim());
                try (InputStream in = Files.newInputStream(p)) {
                    b = STRICT.readValue(in, Balance.class);
                }
                log.info("Loaded balance from {}", p.toAbsolutePath());
            }
            b.validate();
            return b;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read balance file: " + e.getMessage(), e);
        }
    }

    private static void reconcile(Balance configured, JdbcTemplate jdbc, Clock clock, WorldService world,
                                  PlayerStateStore store) {
        List<String> stored = jdbc.queryForList("SELECT balance::text FROM balance_state WHERE id = 1 FOR UPDATE",
                String.class);
        JsonNode configuredJson;
        try {
            // Round-trip through text so node types match what is read back from jsonb.
            configuredJson = STRICT.readTree(STRICT.writeValueAsString(configured));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        Instant now = clock.instant();
        if (stored.isEmpty()) {
            jdbc.update("INSERT INTO balance_state (id, balance, loaded_at) VALUES (1, ?::jsonb, ?)",
                    configuredJson.toString(), Timestamp.from(now));
            return;
        }
        Balance old;
        try {
            JsonNode storedJson = STRICT.readTree(stored.get(0));
            if (storedJson.equals(configuredJson)) {
                return;
            }
            old = STRICT.treeToValue(storedJson, Balance.class);
        } catch (IOException e) {
            throw new IllegalStateException("Persisted balance_state is unreadable; refusing to start", e);
        }
        int settled = 0;
        for (Long userId : jdbc.queryForList("SELECT user_id FROM player_state ORDER BY user_id FOR UPDATE", Long.class)) {
            PlayerState s = store.load(userId);
            Production.settle(s, old, world.multipliers(), now);
            store.save(userId, s);
            settled++;
        }
        jdbc.update("UPDATE balance_state SET balance = ?::jsonb, loaded_at = ? WHERE id = 1",
                configuredJson.toString(), Timestamp.from(now));
        log.info("Balance changed: settled {} players with the previous balance before applying the new one", settled);
    }
}
