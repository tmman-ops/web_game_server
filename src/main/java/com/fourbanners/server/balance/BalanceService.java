package com.fourbanners.server.balance;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.config.GameProperties;
import com.fourbanners.server.economy.PlayerState;
import com.fourbanners.server.economy.PlayerStateStore;
import com.fourbanners.server.economy.Production;
import com.fourbanners.server.world.WorldService;

/**
 * Owns the effective balance stored in {@code balance_state} (the single source of truth).
 *
 * <p><b>Reads</b>: {@link #snapshot()} reads the committed row with {@code SELECT ... FOR SHARE}
 * inside the caller's transaction, so a publication cannot commit while an economy command that
 * already read the balance is still running. Parsed values are cached per (revision, row xmin);
 * the cache is only a parse cache, never a source of truth.
 *
 * <p><b>Lock order</b>: balance row first, then player rows (ascending user id when locking many).
 *
 * <p><b>Publication</b> ({@link #publish}, startup file changes and the legacy upgrade): lock the
 * balance row FOR UPDATE, settle every player up to the publication instant with the old balance,
 * then store the new balance with revision + 1 and an audit row, all in one transaction.
 *
 * <p><b>Startup</b>: an empty table is seeded from {@code GAME_BALANCE_PATH} or the bundled
 * defaults. Otherwise the stored balance is kept (the bundled default never replaces it). An
 * explicit {@code GAME_BALANCE_PATH} is applied only when its canonical content hash differs from
 * the last file hash applied, so restarting with an unchanged file preserves admin edits.
 */
@Service
public class BalanceService {

    private static final Logger log = LoggerFactory.getLogger(BalanceService.class);

    public static final ObjectMapper STRICT = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_CREATOR_PROPERTIES)
            .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .build();

    /** Effective balance and its publication revision. */
    public record Snapshot(long revision, Balance balance) {
    }

    private record Cached(long revision, String xmin, Snapshot snapshot) {
    }

    private record FileBalance(Balance balance, String sha256) {
    }

    private record Stored(Balance balance, boolean legacy) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final WorldService world;
    private final PlayerStateStore store;
    private volatile Cached cache;

    public BalanceService(GameProperties props, JdbcTemplate jdbc, TransactionTemplate tx, Clock clock,
                          WorldService world, PlayerStateStore store) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
        this.world = world;
        this.store = store;
        FileBalance file = loadFile(props.balancePath());
        tx.executeWithoutResult(status -> reconcile(file));
    }

    /** The effective balance; inside a transaction the row stays share-locked until commit. */
    public Balance current() {
        return snapshot().balance();
    }

    /** Effective balance plus revision, read from PostgreSQL (FOR SHARE unless the transaction is read-only). */
    public Snapshot snapshot() {
        boolean readOnly = TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isCurrentTransactionReadOnly();
        Map<String, Object> row = jdbc.queryForMap("SELECT revision, xmin::text AS x, balance::text AS b FROM balance_state WHERE id = 1"
                + (readOnly ? "" : " FOR SHARE"));
        long revision = ((Number) row.get("revision")).longValue();
        String xmin = (String) row.get("x");
        Cached c = cache;
        if (c != null && c.revision() == revision && c.xmin().equals(xmin)) {
            return c.snapshot();
        }
        Snapshot s = new Snapshot(revision, parseStored((String) row.get("b")).balance());
        cache = new Cached(revision, xmin, s);
        return s;
    }

    /**
     * Publishes a new balance (admin edit). Validates, checks the optimistic revision, settles all
     * players with the old balance up to now, then stores and audits the new one atomically.
     *
     * @throws ApiException 400 {@code INVALID_BALANCE}, 409 {@code STALE_REVISION}
     */
    public Snapshot publish(Balance next, long expectedRevision, long editorId) {
        validateOrBadRequest(next);
        return tx.execute(status -> {
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT revision, balance::text AS b FROM balance_state WHERE id = 1 FOR UPDATE");
            long revision = ((Number) row.get("revision")).longValue();
            if (revision != expectedRevision) {
                throw ApiException.conflict("STALE_REVISION",
                        "The balance was changed by someone else (current revision " + revision + "); reload and retry.");
            }
            String oldJson = (String) row.get("b");
            Balance old = parseStored(oldJson).balance();
            Instant now = clock.instant();
            int settled = settleAll(old, now);
            long newRevision = revision + 1;
            String newJson = write(next);
            update(newJson, now, newRevision, editorId, null);
            audit(revision, newRevision, oldJson, newJson, editorId, "ADMIN", now);
            log.info("Balance revision {} published by user {} (settled {} players first)", newRevision, editorId, settled);
            return new Snapshot(newRevision, next);
        });
    }

    /** Parses a complete balance JSON tree strictly and validates it; failures are 400 INVALID_BALANCE. */
    public static Balance parseStrict(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw ApiException.badRequest("INVALID_BALANCE", "balance must be a JSON object.");
        }
        Balance b;
        try {
            b = STRICT.treeToValue(node, Balance.class);
        } catch (JsonProcessingException | IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_BALANCE", "Invalid balance: " + describe(e));
        }
        validateOrBadRequest(b);
        return b;
    }

    private static void validateOrBadRequest(Balance b) {
        if (b == null) {
            throw ApiException.badRequest("INVALID_BALANCE", "balance is required.");
        }
        try {
            b.validate();
        } catch (IllegalStateException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_BALANCE", e.getMessage());
        }
    }

    private static String describe(Exception e) {
        if (e instanceof JsonProcessingException j) {
            String msg = j.getOriginalMessage();
            String path = j instanceof com.fasterxml.jackson.databind.JsonMappingException m ? m.getPathReference() : null;
            msg = msg == null ? "unreadable value" : msg.lines().findFirst().orElse(msg);
            if (msg.length() > 200) {
                msg = msg.substring(0, 200);
            }
            return path == null ? msg : msg + " at " + path.replaceAll("^[^\\[]*", "");
        }
        return "unreadable value";
    }

    // --- startup ---------------------------------------------------------------------------

    private static FileBalance loadFile(String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        Path p = Path.of(path.trim());
        try (InputStream in = Files.newInputStream(p)) {
            Balance b = STRICT.readValue(in, Balance.class);
            b.validate();
            log.info("Read balance file {}", p.toAbsolutePath());
            return new FileBalance(b, sha256(write(b)));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read balance file " + p + ": " + e.getMessage(), e);
        }
    }

    private static Balance bundled() {
        try (InputStream in = new ClassPathResource("balance-default.json").getInputStream()) {
            Balance b = STRICT.readValue(in, Balance.class);
            b.validate();
            return b;
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read bundled balance: " + e.getMessage(), e);
        }
    }

    private void reconcile(FileBalance file) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT revision, balance::text AS b, source_file_sha256 AS h FROM balance_state WHERE id = 1 FOR UPDATE");
        Instant now = clock.instant();
        if (rows.isEmpty()) {
            Balance seed = file != null ? file.balance() : bundled();
            String json = write(seed);
            jdbc.update("INSERT INTO balance_state (id, balance, loaded_at, revision, source_file_sha256) "
                    + "VALUES (1, ?::jsonb, ?, 1, ?)", json, Timestamp.from(now), file != null ? file.sha256() : null);
            audit(null, 1, null, json, null, "SEED", now);
            log.info("Seeded balance revision 1 from {}", file != null ? "GAME_BALANCE_PATH" : "bundled defaults");
            return;
        }
        Map<String, Object> row = rows.get(0);
        long revision = ((Number) row.get("revision")).longValue();
        String storedJson = (String) row.get("b");
        String storedHash = (String) row.get("h");
        Stored stored;
        try {
            stored = parseStored(storedJson);
            stored.balance().validate();
        } catch (RuntimeException e) {
            throw new IllegalStateException("Persisted balance_state is unreadable or invalid; refusing to start", e);
        }
        Balance effective = stored.balance();

        if (stored.legacy()) {
            // Elapsed time so far was earned at the legacy single rate; settle it before the upgrade.
            int settled = settleAll(effective, now);
            Balance upgraded = effective.withRules(Balance.Rules.defaults());
            upgraded.validate();
            String json = write(upgraded);
            revision++;
            update(json, now, revision, null, null);
            audit(revision - 1, revision, storedJson, json, null, "UPGRADE", now);
            log.info("Upgraded legacy balance to revision {} with default rules (settled {} players first)", revision, settled);
            effective = upgraded;
            storedJson = json;
        }

        if (file != null && !file.sha256().equals(storedHash)) {
            String json = write(file.balance());
            if (tree(json).equals(tree(write(effective)))) {
                jdbc.update("UPDATE balance_state SET source_file_sha256 = ? WHERE id = 1", file.sha256());
                return;
            }
            int settled = settleAll(effective, now);
            revision++;
            update(json, now, revision, null, file.sha256());
            audit(revision - 1, revision, storedJson, json, null, "FILE", now);
            log.info("Applied changed GAME_BALANCE_PATH as revision {} (settled {} players first)", revision, settled);
        } else if (file != null) {
            log.info("GAME_BALANCE_PATH unchanged since last applied; keeping balance revision {}", revision);
        }
    }

    // --- helpers ---------------------------------------------------------------------------

    private int settleAll(Balance old, Instant now) {
        int settled = 0;
        for (Long userId : jdbc.queryForList("SELECT user_id FROM player_state ORDER BY user_id FOR UPDATE", Long.class)) {
            PlayerState s = store.load(userId);
            Production.settle(s, old, world.multipliers(), now);
            store.save(userId, s);
            settled++;
        }
        return settled;
    }

    private void update(String json, Instant now, long revision, Long editorId, String fileHash) {
        jdbc.update("UPDATE balance_state SET balance = ?::jsonb, loaded_at = ?, revision = ?, updated_by = ?, "
                        + "source_file_sha256 = COALESCE(?, source_file_sha256) WHERE id = 1",
                json, Timestamp.from(now), revision, editorId, fileHash);
    }

    private void audit(Long oldRevision, long newRevision, String oldJson, String newJson, Long editorId, String source,
                       Instant at) {
        jdbc.update("INSERT INTO balance_audit (old_revision, new_revision, old_balance, new_balance, editor_id, source, "
                        + "published_at) VALUES (?, ?, ?::jsonb, ?::jsonb, ?, ?, ?)",
                oldRevision, newRevision, oldJson, newJson, editorId, source, Timestamp.from(at));
    }

    /** Stored JSON may predate {@code rules}; such a legacy balance gets {@link Balance.Rules#legacy()}. */
    private static Stored parseStored(String json) {
        try {
            JsonNode node = STRICT.readTree(json);
            boolean legacy = node instanceof ObjectNode o && !o.has("rules");
            if (legacy) {
                ((ObjectNode) node).set("rules", STRICT.valueToTree(Balance.Rules.legacy()));
            }
            if (node instanceof ObjectNode o) {
                upgradeMissing(o);
            }
            return new Stored(STRICT.treeToValue(node, Balance.class), legacy);
        } catch (IOException e) {
            throw new IllegalStateException("Persisted balance is unreadable", e);
        }
    }

    /**
     * Balances stored before land defaults, inventions and the newer rules fields existed get the
     * bundled defaults for exactly those fields, so an old database keeps playing across an upgrade.
     */
    private static void upgradeMissing(ObjectNode o) {
        Balance defaults = bundled();
        if (!o.has("combat")) o.set("combat", STRICT.valueToTree(defaults.combat()));
        if (!o.has("landDefaults")) {
            o.set("landDefaults", STRICT.valueToTree(defaults.landDefaults()));
            // The old starter included the resource buildings and stockpiles. They now belong
            // to every land; do not grant them twice on registration.
            if (o.get("starter") instanceof ObjectNode starter) {
                starter.put("wood", 0).put("iron", 0).put("food", 0);
                var buildings = STRICT.createArrayNode();
                for (JsonNode building : starter.path("buildings")) {
                    String type = building.path("type").asText();
                    if (!List.of("LUMBERYARD", "IRON_MINE", "FARM").contains(type)) {
                        buildings.add(building);
                    }
                }
                starter.set("buildings", buildings);
            }
        }
        if (!o.has("invention")) {
            o.set("invention", STRICT.valueToTree(defaults.invention()));
            for (JsonNode unit : o.path("units")) {
                JsonNode tiers = unit.path("tiers");
                for (int tier = 2; tier <= Balance.TIERS; tier++) {
                    if (tiers.path(tier - 1) instanceof ObjectNode cost) {
                        int factor = tier == 4 ? 4 : 2;
                        for (String resource : List.of("money", "wood", "iron", "food")) {
                            cost.put(resource, cost.path(resource).asLong() * factor);
                        }
                    }
                }
            }
        }
        if (o.get("buildings") instanceof ObjectNode buildings && !buildings.has("TECHNOLOGY")) {
            buildings.set("TECHNOLOGY", STRICT.valueToTree(defaults.buildings().get("TECHNOLOGY")));
        }
        if (o.get("rules") instanceof ObjectNode r) {
            Balance.Rules dr = defaults.rules();
            if (!r.has("militaryMaxLevel")) {
                r.put("militaryMaxLevel", dr.militaryMaxLevel());
            }
            if (!r.has("trainingTimeFactorByTier")) {
                r.set("trainingTimeFactorByTier", STRICT.valueToTree(dr.trainingTimeFactorByTier()));
            }
        }
    }

    private static String write(Balance b) {
        try {
            return STRICT.writeValueAsString(b);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static JsonNode tree(String json) {
        try {
            return STRICT.readTree(json);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
