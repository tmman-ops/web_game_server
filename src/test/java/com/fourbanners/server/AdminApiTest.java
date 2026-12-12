package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.DecimalNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fourbanners.server.support.ApiClient;
import com.fourbanners.server.support.IntegrationTestBase;

/**
 * Live balance administration. Tests share the application schema with other test classes, so
 * every test restores the balance it found.
 */
class AdminApiTest extends IntegrationTestBase {

    private static final String PATH = "/api/admin/balance";

    private ApiClient admin;
    private long adminId;
    private JsonNode original;

    @org.springframework.beans.factory.annotation.Autowired
    com.fourbanners.server.battle.BattleService battles;
    @org.springframework.beans.factory.annotation.Autowired
    com.fourbanners.server.world.WorldService world;

    @Test
    void soldierAbilitiesAreValidatedAndSnapshottedForNewBattles() throws Exception {
        var env=admin.get(PATH).body();
        ObjectNode edited=original.deepCopy();
        ((ArrayNode)edited.at("/combat/tierHp")).set(0,DecimalNode.valueOf(BigDecimal.ZERO));
        assertThat(admin.post(PATH,envelope(env.path("revision").asLong(),edited)).status()).isEqualTo(400);
        ((ArrayNode)edited.at("/combat/tierHp")).set(0,DecimalNode.valueOf(BigDecimal.valueOf(123)));
        ((ArrayNode)edited.at("/combat/tierAttack")).set(1,DecimalNode.valueOf(BigDecimal.valueOf(17)));
        assertThat(admin.post(PATH,envelope(env.path("revision").asLong(),edited)).status()).isEqualTo(200);
        String city=world.world().cities().stream().filter(c->c.countryId()==null&&!c.battleActive()).findFirst().orElseThrow().id();
        String country=admin.get("/api/me").body().at("/player/countryId").asText();
        var army=BattleEngineTest.army(java.util.UUID.randomUUID().toString(),country,9,1,500);
        army.cityId=city;army.ownerId=""+adminId;army.leaderId=java.util.UUID.randomUUID().toString();
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",
                army.id,adminId,army.leaderId,city,new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().writeValueAsString(army));
        try {
            battles.startIfNeeded(city);
            assertThat(battles.latest(city).state().settings.tierHp[0]).isEqualTo(123);
            assertThat(battles.latest(city).state().settings.tierAttack[1]).isEqualTo(17);
            var published=admin.get(PATH).body();
            assertThat(published.at("/balance/combat/tierHp/0").asDouble()).isEqualTo(123);
            assertThat(published.at("/balance/combat/tierAttack/1").asDouble()).isEqualTo(17);
            assertThat(admin.post(PATH,envelope(published.path("revision").asLong(),original)).status()).isEqualTo(200);
            assertThat(battles.latest(city).state().settings.tierHp[0]).isEqualTo(123);
        } finally {
            jdbc.update("DELETE FROM battle WHERE city_id=?",city);
            jdbc.update("DELETE FROM army WHERE id=?::uuid",army.id);
        }
    }

    @BeforeEach
    void promoteAdmin() {
        admin = player("admin");
        adminId = userId(admin);
        assertThat(jdbc.queryForObject("SELECT is_admin FROM game_user WHERE id = ?", Boolean.class, adminId))
                .as("registration never grants admin").isFalse();
        jdbc.update("UPDATE game_user SET is_admin = TRUE WHERE id = ?", adminId);
        original = admin.get(PATH).body().get("balance").deepCopy();
    }

    @AfterEach
    void restoreBalance() {
        JsonNode env = admin.get(PATH).body();
        if (!env.get("balance").equals(original)) {
            ApiClient.Response r = admin.post(PATH, envelope(env.get("revision").asLong(), original));
            assertThat(r.status()).as("restore: %s", r.body()).isEqualTo(200);
        }
    }

    private static long userId(ApiClient c) {
        return Long.parseLong(c.get("/api/me").body().at("/player/id").asText());
    }

    private static ObjectNode envelope(long revision, JsonNode balance) {
        ObjectNode n = JsonNodeFactory.instance.objectNode();
        n.put("revision", revision);
        n.set("balance", balance);
        return n;
    }

    private JsonNode current() {
        ApiClient.Response r = admin.get(PATH);
        assertThat(r.status()).isEqualTo(200);
        return r.body();
    }

    /** Posts the current balance changed by {@code edit} against the current revision. */
    private ApiClient.Response edit(Consumer<ObjectNode> edit) {
        JsonNode env = current();
        ObjectNode b = env.get("balance").deepCopy();
        edit.accept(b);
        return admin.post(PATH, envelope(env.get("revision").asLong(), b));
    }

    @Test
    void onlySignedInAdminsMayReadOrPublish() {
        ApiClient anon = client();
        anon.session();
        assertThat(anon.get(PATH).status()).isEqualTo(401);
        assertThat(anon.post(PATH, envelope(1, original)).status()).isIn(401, 403);

        ApiClient player = player("notadmin");
        ApiClient.Response get = player.get(PATH);
        assertThat(get.status()).isEqualTo(403);
        assertThat(get.code()).isEqualTo("FORBIDDEN");
        assertThat(get.body().toString()).doesNotContain("landCost");
        long revision = current().get("revision").asLong();
        ApiClient.Response post = player.post(PATH, envelope(revision, original));
        assertThat(post.status()).isEqualTo(403);
        assertThat(post.code()).isEqualTo("FORBIDDEN");

        ApiClient.Response noCsrf = admin.post(PATH, envelope(revision, original), false);
        assertThat(noCsrf.status()).isEqualTo(403);
        assertThat(noCsrf.code()).isEqualTo("CSRF_INVALID");
        assertThat(current().get("revision").asLong()).isEqualTo(revision);

        JsonNode env = current();
        assertThat(env.at("/balance/rules/productionMultiplier").asDouble()).isEqualTo(2);
        assertThat(env.at("/balance/rules/resourceMaxLevel").asInt()).isEqualTo(10);
        assertThat(env.at("/balance/rules/militaryMaxLevel").asInt()).isEqualTo(10);
        assertThat(env.at("/balance/rules/otherMaxLevel").asInt()).isEqualTo(4);
        assertThat(env.at("/balance/rules/trainingTimeFactorByTier").toString()).isEqualTo("[1,2,2,4]");
        assertThat(env.at("/balance/landDefaults/wood").asLong()).isEqualTo(500);
        assertThat(env.at("/balance/landDefaults/buildings").size()).isEqualTo(3);
        assertThat(env.at("/balance/starter/wood").asLong()).isZero();
        assertThat(env.at("/balance/invention/tiers").size()).isEqualTo(4);
        assertThat(env.at("/balance/rules/buildingSecondsPerLevel").asLong()).isEqualTo(60);
        assertThat(env.at("/balance/rules/trainingSecondsPerSoldier").asLong()).isEqualTo(5);
        assertThat(env.at("/balance/rules/transferSecondsPerRoute").asLong()).isEqualTo(60);
        assertThat(env.at("/balance/rules/transferMoneyPerResource").asDouble()).isEqualTo(0.1);
        assertThat(env.at("/balance/rules/travelSecondsPerRoute/INFANTRY").asInt()).isEqualTo(120);
        assertThat(env.at("/balance/rules/travelSecondsPerRoute/CAVALRY").asInt()).isEqualTo(60);
        assertThat(env.at("/balance/rules/travelSecondsPerRoute/ARCHER").asInt()).isEqualTo(120);
        assertThat(env.at("/balance/landCost").asLong()).isEqualTo(1000);
    }

    @Test
    void publicationSettlesOldRatesFirstKeepsQueuedJobsAndAppliesNewValuesLive() {
        ApiClient p = player("tuned");
        JsonNode m0 = p.get("/api/me").body();
        String land = m0.at("/lands/0/id").asText();
        clock.advance(Duration.ofHours(1));
        // Queue a warehouse upgrade (level 2: 120 s) under the old rules.
        JsonNode queued = p.post("/api/lands/" + land + "/build", Map.of("slot", 0, "type", "WAREHOUSE")).body();
        JsonNode job = queued.at("/jobs/0");
        Instant t1 = clock.instant();
        long wood1 = queued.at("/lands/0/wood").asLong();
        assertThat(wood1).isEqualTo(500 + 120 - 240);

        clock.advance(Duration.ofSeconds(60));
        long before = current().get("revision").asLong();
        ApiClient.Response published = edit(b -> {
            ObjectNode rules = (ObjectNode) b.get("rules");
            rules.put("productionMultiplier", 4);
            rules.put("buildingSecondsPerLevel", 600);
            ((ObjectNode) b.at("/buildings/WAREHOUSE/cost")).put("wood", 1200);
            ((ObjectNode) b.at("/buildings/LUMBERYARD/cost")).put("money", 7);
        });
        assertThat(published.status()).as("%s", published.body()).isEqualTo(200);
        assertThat(published.body().get("revision").asLong()).isEqualTo(before + 1);
        assertThat(published.body().at("/balance/rules/productionMultiplier").asDouble()).isEqualTo(4);
        assertThat(current().get("revision").asLong()).isEqualTo(before + 1);

        JsonNode catalog = client().get("/api/catalog").body();
        assertThat(catalog.get("revision").asLong()).isEqualTo(before + 1);
        assertThat(catalog.at("/rules/productionMultiplier").asDouble()).isEqualTo(4);
        assertThat(catalog.at("/buildings/0/type").asText()).isEqualTo("LUMBERYARD");
        assertThat(catalog.at("/buildings/0/baseProductionPerHour").asDouble()).isEqualTo(240);

        // The queued job keeps its original timing and cost.
        JsonNode m1 = p.get("/api/me").body();
        assertThat(m1.at("/jobs/0")).isEqualTo(job);
        assertThat(Instant.parse(job.get("finishesAt").asText())).isEqualTo(t1.plusSeconds(120));
        // 60 s at the old 120/h were settled at publication (+2), not at the new rate.
        assertThat(m1.at("/lands/0/wood").asLong()).isEqualTo(wood1 + 2);

        clock.advance(Duration.ofHours(1));
        JsonNode m2 = p.get("/api/me").body();
        assertThat(m2.get("jobs").size()).isZero();
        int warehouseLevel = 0;
        for (JsonNode bl : m2.at("/lands/0/buildings")) {
            if (bl.get("slot").asInt() == 0) {
                assertThat(bl.get("type").asText()).isEqualTo("WAREHOUSE");
                warehouseLevel = bl.get("level").asInt();
            }
        }
        assertThat(warehouseLevel).isEqualTo(2);
        assertThat(m2.at("/lands/0/wood").asLong()).isEqualTo(wood1 + 2 + 240);
        assertThat(m2.at("/lands/0/production/wood").asDouble()).isEqualTo(240);

        // New jobs use the new values.
        JsonNode b2 = p.post("/api/lands/" + land + "/build", Map.of("slot", 1, "type", "LUMBERYARD")).body();
        assertThat(m2.at("/player/money").asLong() - b2.at("/player/money").asLong()).isEqualTo(7);
        assertThat(Instant.parse(b2.at("/jobs/0/finishesAt").asText())).isEqualTo(clock.instant().plusSeconds(600));

        Map<String, Object> audit = jdbc.queryForMap("SELECT old_revision, editor_id, source, published_at, "
                + "(old_balance->'rules'->>'productionMultiplier')::float8 AS old_mult, "
                + "(new_balance->'rules'->>'productionMultiplier')::float8 AS new_mult "
                + "FROM balance_audit WHERE new_revision = ?", before + 1);
        assertThat(((Number) audit.get("old_revision")).longValue()).isEqualTo(before);
        assertThat(((Number) audit.get("editor_id")).longValue()).isEqualTo(adminId);
        assertThat(audit.get("source")).isEqualTo("ADMIN");
        assertThat(((Number) audit.get("old_mult")).doubleValue()).isEqualTo(2);
        assertThat(((Number) audit.get("new_mult")).doubleValue()).isEqualTo(4);
        assertThat(((java.sql.Timestamp) audit.get("published_at")).toInstant()).isEqualTo(t1.plusSeconds(60));
        assertThat(jdbc.queryForObject("SELECT updated_by FROM balance_state WHERE id = 1", Long.class)).isEqualTo(adminId);
    }

    @Test
    void staleRevisionsConflictAndOnlyOneConcurrentPublishWins() throws Exception {
        JsonNode env = current();
        long rev = env.get("revision").asLong();
        ObjectNode b = env.get("balance").deepCopy();
        b.put("recruitCost", 801);
        ExecutorService pool = Executors.newFixedThreadPool(3);
        try {
            List<Callable<ApiClient.Response>> calls = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                calls.add(() -> admin.post(PATH, envelope(rev, b)));
            }
            int ok = 0;
            for (Future<ApiClient.Response> f : pool.invokeAll(calls)) {
                ApiClient.Response r = f.get();
                if (r.status() == 200) {
                    ok++;
                } else {
                    assertThat(r.status()).isEqualTo(409);
                    assertThat(r.code()).isEqualTo("STALE_REVISION");
                }
            }
            assertThat(ok).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        assertThat(current().get("revision").asLong()).isEqualTo(rev + 1);
        ApiClient.Response stale = admin.post(PATH, envelope(rev, original));
        assertThat(stale.status()).isEqualTo(409);
        assertThat(current().at("/balance/recruitCost").asLong()).isEqualTo(801);
    }

    @Test
    void invalidBodiesAreRejectedWithoutPublishing() {
        long rev = current().get("revision").asLong();
        List<Consumer<ObjectNode>> invalid = List.of(
                b -> b.put("landCost", -5),
                b -> b.remove("landCost"),
                b -> b.remove("rules"),
                b -> b.putNull("rules"),
                b -> b.put("landCost", "1000"),
                b -> b.put("maxLands", 1.5),
                b -> b.put("surprise", 1),
                b -> ((ObjectNode) b.get("rules")).put("productionMultiplier", -1),
                b -> ((ObjectNode) b.get("rules")).set("productionMultiplier", DecimalNode.valueOf(new BigDecimal("1e400"))),
                b -> ((ObjectNode) b.get("rules")).put("resourceMaxLevel", 0),
                b -> ((ObjectNode) b.get("rules")).put("transferMoneyPerResource", Double.MAX_VALUE),
                b -> ((ObjectNode) b.get("rules")).put("buildingSecondsPerLevel", -60),
                b -> ((ObjectNode) b.get("rules")).remove("trainingSecondsPerSoldier"),
                b -> ((ObjectNode) b.at("/rules/travelSecondsPerRoute")).remove("CAVALRY"),
                b -> ((ObjectNode) b.at("/rules/travelSecondsPerRoute")).putNull("CAVALRY"),
                b -> ((ObjectNode) b.at("/rules/travelSecondsPerRoute")).put("DRAGON", 5),
                b -> ((ObjectNode) b.at("/buildings/LUMBERYARD")).put("baseProductionPerHour", -1),
                b -> ((ObjectNode) b.at("/buildings/LUMBERYARD/cost")).remove("food"),
                b -> ((ObjectNode) b.at("/starter/buildings/1")).put("level", 11),
                b -> ((ObjectNode) b.at("/starter/buildings/0")).put("slot", 20),
                b -> b.remove("landDefaults"),
                b -> ((ObjectNode) b.get("landDefaults")).put("wood", -1),
                b -> ((ObjectNode) b.at("/landDefaults/buildings/0")).put("type", "CASTLE"),
                b -> b.remove("invention"),
                b -> ((ArrayNode) b.at("/invention/tiers")).remove(3),
                b -> ((ObjectNode) b.at("/invention/tiers/1")).put("seconds", -1),
                b -> ((ObjectNode) b.get("rules")).put("militaryMaxLevel", 0),
                b -> ((ArrayNode) b.at("/rules/trainingTimeFactorByTier")).remove(3));
        for (int i = 0; i < invalid.size(); i++) {
            ApiClient.Response r = edit(invalid.get(i));
            assertThat(r.status()).as("case %d: %s", i, r.body()).isEqualTo(400);
            assertThat(r.code()).as("case %d", i).isEqualTo("INVALID_BALANCE");
        }
        ObjectNode valid = original.deepCopy();
        assertThat(admin.post(PATH, Map.of("balance", valid)).status()).isEqualTo(400);
        assertThat(admin.post(PATH, Map.of("revision", "x", "balance", valid)).status()).isEqualTo(400);
        assertThat(admin.post(PATH, Map.of("revision", rev, "balance", valid, "extra", 1)).status()).isEqualTo(400);
        assertThat(admin.post(PATH, null).status()).isEqualTo(400);
        assertThat(current().get("revision").asLong()).as("nothing published").isEqualTo(rev);
        assertThat(current().get("balance")).isEqualTo(original);
    }
}
