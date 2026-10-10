package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fourbanners.server.support.ApiClient;
import com.fourbanners.server.support.IntegrationTestBase;

class EconomyApiTest extends IntegrationTestBase {

    private static final long DAILY = 500;

    private JsonNode me(ApiClient c) {
        ApiClient.Response r = c.get("/api/me");
        assertThat(r.status()).isEqualTo(200);
        return r.body();
    }

    private JsonNode cost(String buildingType) {
        for (JsonNode b : client().get("/api/catalog").body().get("buildings")) {
            if (b.get("type").asText().equals(buildingType)) {
                return b.get("cost");
            }
        }
        throw new AssertionError(buildingType);
    }

    private static String landId(JsonNode me) {
        return me.at("/lands/0/id").asText();
    }

    private static long daysBetween(Instant a, Instant b) {
        return ChronoUnit.DAYS.between(LocalDate.ofInstant(a, ZoneOffset.UTC), LocalDate.ofInstant(b, ZoneOffset.UTC));
    }

    private ApiClient.Response build(ApiClient c, String landId, Object slot, String type) {
        return c.post("/api/lands/" + landId + "/build", slot == null ? Map.of("type", type) : Map.of("slot", slot, "type", type));
    }

    @Test
    void newAccountGetsStarterLandAndPrivateState() {
        ApiClient c = player("start");
        JsonNode me = me(c);
        assertThat(me.at("/player/money").asLong()).isEqualTo(3000 + DAILY);
        assertThat(me.at("/player/level").asInt()).isEqualTo(1);
        assertThat(me.get("lands").size()).isEqualTo(1);
        JsonNode land = me.at("/lands/0");
        assertThat(land.get("wood").asLong()).isEqualTo(600);
        assertThat(land.get("capacity").asLong()).isEqualTo(4000);
        assertThat(land.get("buildings").size()).isEqualTo(5);
        assertThat(land.at("/production/wood").asDouble()).isEqualTo(60);
        assertThat(land.at("/production/money").asDouble()).isEqualTo(40);
        assertThat(me.get("leaders").size()).isZero();
        assertThat(me.get("recruitAvailableAt").isNull()).isTrue();
    }

    @Test
    void buildChargesCatalogCostsTimesLevelAndEnforcesRules() {
        ApiClient c = player("build");
        JsonNode before = me(c);
        String land = landId(before);
        JsonNode cost = cost("LUMBERYARD");

        JsonNode after = build(c, land, 1, "LUMBERYARD").body();
        assertDeducted(before, after, cost, 1);

        for (int level = 2; level <= 4; level++) {
            JsonNode prev = after;
            ApiClient.Response r = build(c, land, 1, "LUMBERYARD");
            assertThat(r.status()).as("upgrade to %d", level).isEqualTo(200);
            after = r.body();
            assertDeducted(prev, after, cost, level);
        }
        assertThat(after.at("/lands/0/production/wood").asDouble()).isEqualTo(60 + 60 * 4);

        assertThat(build(c, land, 1, "LUMBERYARD").code()).isEqualTo("MAX_LEVEL_REACHED");
        assertThat(build(c, land, 1, "FARM").code()).isEqualTo("SLOT_OCCUPIED");
        assertThat(build(c, land, 16, "FARM").code()).isEqualTo("INVALID_SLOT");
        assertThat(build(c, land, -1, "FARM").code()).isEqualTo("INVALID_SLOT");
        assertThat(build(c, land, null, "FARM").code()).isEqualTo("INVALID_SLOT");
        assertThat(build(c, land, 2, "CASTLE").code()).isEqualTo("INVALID_BUILDING_TYPE");

        // All wood was spent on the level-4 upgrade; further wood costs are unaffordable and charge nothing.
        assertThat(after.at("/lands/0/wood").asLong()).isZero();
        ApiClient.Response poor = build(c, land, 2, "WAREHOUSE");
        assertThat(poor.status()).isEqualTo(409);
        assertThat(poor.code()).isEqualTo("INSUFFICIENT_RESOURCES");
        assertThat(me(c)).isEqualTo(after);
    }

    private static void assertDeducted(JsonNode before, JsonNode after, JsonNode cost, int factor) {
        assertThat(before.at("/player/money").asLong() - after.at("/player/money").asLong()).isEqualTo(cost.get("money").asLong() * factor);
        for (String r : List.of("wood", "iron", "food")) {
            assertThat(before.at("/lands/0/" + r).asLong() - after.at("/lands/0/" + r).asLong())
                    .as(r).isEqualTo(cost.get(r).asLong() * factor);
        }
    }

    @Test
    void playersCannotTouchOrSeeForeignLands() {
        ApiClient alice = player("alice");
        ApiClient bob = player("bob");
        JsonNode aliceBefore = me(alice);
        String aliceLand = landId(aliceBefore);

        ApiClient.Response b1 = bob.post("/api/lands/" + aliceLand + "/build", Map.of("slot", 1, "type", "FARM"));
        assertThat(b1.status()).isEqualTo(404);
        assertThat(b1.code()).isEqualTo("LAND_NOT_FOUND");
        ApiClient.Response b2 = bob.post("/api/lands/" + aliceLand + "/train", Map.of("type", "INFANTRY", "tier", 1, "count", 1));
        assertThat(b2.code()).isEqualTo("LAND_NOT_FOUND");

        assertThat(me(alice)).isEqualTo(aliceBefore);
        JsonNode bobMe = me(bob);
        assertThat(bobMe.toString()).doesNotContain(aliceLand).doesNotContain(aliceBefore.at("/player/username").asText());
        assertThat(bobMe.get("lands").size()).isEqualTo(1);
    }

    @Test
    void offlineProductionRespectsWarehouseCapAndDailyMoneyIsGrantedOnce() {
        ApiClient c = player("prod");
        JsonNode m0 = me(c);
        Instant t0 = clock.instant();

        clock.advance(Duration.ofHours(2));
        JsonNode m1 = me(c);
        Instant t1 = clock.instant();
        assertThat(m1.at("/lands/0/wood").asLong()).isEqualTo(600 + 120);
        assertThat(m1.at("/lands/0/iron").asLong()).isEqualTo(600 + 90);
        assertThat(m1.at("/lands/0/food").asLong()).isEqualTo(600 + 120);
        assertThat(m1.at("/player/money").asLong())
                .isEqualTo(m0.at("/player/money").asLong() + 80 + DAILY * daysBetween(t0, t1));

        clock.advance(Duration.ofHours(1000));
        JsonNode m2 = me(c);
        Instant t2 = clock.instant();
        long cap = m2.at("/lands/0/capacity").asLong();
        assertThat(cap).isEqualTo(4000);
        assertThat(m2.at("/lands/0/wood").asLong()).isEqualTo(cap);
        assertThat(m2.at("/lands/0/iron").asLong()).isEqualTo(cap);
        assertThat(m2.at("/lands/0/food").asLong()).isEqualTo(cap);
        long expectedMoney = m1.at("/player/money").asLong() + 40 * 1000 + DAILY * daysBetween(t1, t2);
        assertThat(m2.at("/player/money").asLong()).isEqualTo(expectedMoney);
        assertThat(m2.at("/player/money").asLong()).isGreaterThan(cap);

        // Repeated reads at the same instant never re-credit production or daily money.
        assertThat(me(c)).isEqualTo(m2);
        assertThat(me(c)).isEqualTo(m2);
    }

    @Test
    void establishLandInFriendlyCitiesOnly() {
        ApiClient c = player("land");
        JsonNode m0 = me(c);
        String country = m0.at("/player/countryId").asText();
        String home = m0.at("/lands/0/cityId").asText();
        String friendly = null;
        String neutral = null;
        for (JsonNode city : client().get("/api/world").body().get("cities")) {
            if (country.equals(city.get("countryId").asText(null)) && !city.get("id").asText().equals(home)) {
                friendly = city.get("id").asText();
            } else if (city.get("countryId").isNull() && neutral == null) {
                neutral = city.get("id").asText();
            }
        }
        long landCost = client().get("/api/catalog").body().get("landCost").asLong();

        JsonNode m1 = c.post("/api/lands", Map.of("cityId", friendly)).body();
        assertThat(m1.get("lands").size()).isEqualTo(2);
        assertThat(m1.at("/player/money").asLong()).isEqualTo(m0.at("/player/money").asLong() - landCost);
        JsonNode newLand = m1.at("/lands/1");
        assertThat(newLand.get("cityId").asText()).isEqualTo(friendly);
        assertThat(newLand.get("wood").asLong() + newLand.get("iron").asLong() + newLand.get("food").asLong()).isZero();
        assertThat(newLand.get("buildings").size()).isZero();

        assertThat(c.post("/api/lands", Map.of("cityId", friendly)).code()).isEqualTo("LAND_ALREADY_IN_CITY");
        assertThat(c.post("/api/lands", Map.of("cityId", home)).code()).isEqualTo("LAND_ALREADY_IN_CITY");
        assertThat(c.post("/api/lands", Map.of("cityId", neutral)).code()).isEqualTo("CITY_NOT_FRIENDLY");
        assertThat(c.post("/api/lands", Map.of("cityId", "city-999")).code()).isEqualTo("CITY_NOT_FOUND");
        assertThat(me(c).get("lands").size()).isEqualTo(2);

        // Expansion must be usable without minting a second starter package.
        String destination = newLand.get("id").asText();
        String transferPath = "/api/lands/" + landId(m0) + "/transfer";
        Map<String, Object> supplies = Map.of("targetLandId", destination, "wood", 300, "iron", 100, "food", 50);
        ApiClient.Response sent = c.post(transferPath, supplies);
        assertThat(sent.status()).isEqualTo(200);
        JsonNode supplied = sent.body();
        assertThat(supplied.at("/lands/0/wood").asLong()).isEqualTo(300);
        assertThat(supplied.at("/lands/1/wood").asLong()).isEqualTo(300);
        assertThat(supplied.at("/lands/1/iron").asLong()).isEqualTo(100);
        assertThat(supplied.at("/lands/1/food").asLong()).isEqualTo(50);
        assertThat(supplied.at("/player/money")).isEqualTo(m1.at("/player/money"));
        assertThat(c.post(transferPath, Map.of("targetLandId", destination, "wood", 301, "iron", 0, "food", 0)).code())
                .isEqualTo("INSUFFICIENT_RESOURCES");
        assertThat(c.post(transferPath, Map.of("targetLandId", destination, "wood", 1701, "iron", 0, "food", 0)).code())
                .isEqualTo("STORAGE_FULL");
        assertThat(c.post(transferPath, Map.of("targetLandId", destination, "wood", -1, "iron", 0, "food", 0)).code())
                .isEqualTo("INVALID_TRANSFER");
        assertThat(c.post(transferPath, Map.of("targetLandId", destination, "wood", 0.5, "iron", 0, "food", 0)).code())
                .isEqualTo("MALFORMED_REQUEST");
        ApiClient outsider = player("supply");
        assertThat(outsider.post(transferPath, supplies).code()).isEqualTo("LAND_NOT_FOUND");
        assertThat(c.post(transferPath, Map.of("targetLandId", landId(me(outsider)), "wood", 1, "iron", 0, "food", 0)).code())
                .isEqualTo("LAND_NOT_FOUND");
        assertThat(me(c)).isEqualTo(supplied);
        assertThat(build(c, destination, 0, "LUMBERYARD").status()).isEqualTo(200);
    }

    @Test
    void recruitmentRespectsCityCooldownAndCost() {
        ApiClient c = player("recr");
        JsonNode m0 = me(c);
        String home = m0.at("/lands/0/cityId").asText();
        String country = m0.at("/player/countryId").asText();
        String otherFriendly = null;
        for (JsonNode city : client().get("/api/world").body().get("cities")) {
            if (country.equals(city.get("countryId").asText(null)) && !city.get("id").asText().equals(home)) {
                otherFriendly = city.get("id").asText();
            }
        }
        JsonNode catalog = client().get("/api/catalog").body();
        long recruitCost = catalog.get("recruitCost").asLong();
        long cooldown = catalog.get("recruitCooldownSeconds").asLong();

        assertThat(c.post("/api/leaders/recruit", Map.of("cityId", otherFriendly)).code()).isEqualTo("NO_LAND_IN_CITY");

        ApiClient.Response r1 = c.post("/api/leaders/recruit", Map.of("cityId", home));
        assertThat(r1.status()).isEqualTo(200);
        JsonNode m1 = r1.body();
        assertThat(m1.get("leaders").size()).isEqualTo(1);
        JsonNode leader = m1.at("/leaders/0");
        assertThat(leader.get("rarity").asText()).isIn("S", "A", "B", "C", "D", "E");
        assertThat(leader.get("level").asInt()).isEqualTo(1);
        assertThat(leader.get("attack").asInt()).isPositive();
        assertThat(leader.get("name").asText()).isNotBlank();
        assertThat(leader.get("nameZh").asText()).isNotBlank();
        assertThat(m1.at("/player/money").asLong()).isEqualTo(m0.at("/player/money").asLong() - recruitCost);
        assertThat(Instant.parse(m1.get("recruitAvailableAt").asText())).isEqualTo(clock.instant().plusSeconds(cooldown));

        ApiClient.Response r2 = c.post("/api/leaders/recruit", Map.of("cityId", home));
        assertThat(r2.status()).isEqualTo(409);
        assertThat(r2.code()).isEqualTo("RECRUIT_COOLDOWN");
        assertThat(me(c).get("leaders").size()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(cooldown));
        assertThat(c.post("/api/leaders/recruit", Map.of("cityId", home)).status()).isEqualTo(200);
    }

    @Test
    void recruitmentStopsAtTwentyLeaders() {
        ApiClient c = player("cap");
        String home = me(c).at("/lands/0/cityId").asText();
        for (int i = 0; i < 20; i++) {
            ApiClient.Response r = c.post("/api/leaders/recruit", Map.of("cityId", home));
            assertThat(r.status()).as("recruit %d: %s", i, r.body()).isEqualTo(200);
            clock.advance(Duration.ofDays(1));
        }
        ApiClient.Response over = c.post("/api/leaders/recruit", Map.of("cityId", home));
        assertThat(over.code()).isEqualTo("LEADER_LIMIT_REACHED");
        assertThat(me(c).get("leaders").size()).isEqualTo(20);
    }

    @Test
    void concurrentCommandsAreSerializedPerPlayer() throws Exception {
        ApiClient c = player("race");
        JsonNode m0 = me(c);
        String home = m0.at("/lands/0/cityId").asText();
        ExecutorService pool = Executors.newFixedThreadPool(6);
        try {
            List<Callable<ApiClient.Response>> calls = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                calls.add(() -> c.post("/api/leaders/recruit", Map.of("cityId", home)));
            }
            int ok = 0;
            for (Future<ApiClient.Response> f : pool.invokeAll(calls)) {
                ApiClient.Response r = f.get();
                if (r.status() == 200) {
                    ok++;
                } else {
                    assertThat(r.code()).isEqualTo("RECRUIT_COOLDOWN");
                }
            }
            assertThat(ok).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        JsonNode m1 = me(c);
        assertThat(m1.get("leaders").size()).isEqualTo(1);
        assertThat(m1.at("/player/money").asLong()).isEqualTo(m0.at("/player/money").asLong() - 800);
    }

    @Test
    void trainingRequiresBarracksTierAndChargesPerSoldier() {
        ApiClient c = player("train");
        String land = landId(me(c));
        String path = "/api/lands/" + land + "/train";

        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 10)).code()).isEqualTo("BARRACKS_REQUIRED");
        assertThat(build(c, land, 2, "INFANTRY_BARRACKS").status()).isEqualTo(200);
        JsonNode before = me(c);

        JsonNode after = c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 10)).body();
        assertThat(after.at("/lands/0/soldiers/0/type").asText()).isEqualTo("INFANTRY");
        assertThat(after.at("/lands/0/soldiers/0/tier").asInt()).isEqualTo(1);
        assertThat(after.at("/lands/0/soldiers/0/count").asLong()).isEqualTo(10);
        assertThat(before.at("/lands/0/wood").asLong() - after.at("/lands/0/wood").asLong()).isEqualTo(30);
        assertThat(before.at("/lands/0/iron").asLong() - after.at("/lands/0/iron").asLong()).isEqualTo(20);
        assertThat(before.at("/lands/0/food").asLong() - after.at("/lands/0/food").asLong()).isEqualTo(50);

        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 2, "count", 1)).code()).isEqualTo("TIER_LOCKED");
        assertThat(c.post(path, Map.of("type", "CAVALRY", "tier", 1, "count", 1)).code()).isEqualTo("BARRACKS_REQUIRED");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 0)).code()).isEqualTo("INVALID_COUNT");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 1001)).code()).isEqualTo("INVALID_COUNT");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 5, "count", 1)).code()).isEqualTo("INVALID_TIER");
        assertThat(c.post(path, Map.of("type", "DRAGON", "tier", 1, "count", 1)).code()).isEqualTo("INVALID_UNIT_TYPE");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 1000)).code()).isEqualTo("INSUFFICIENT_RESOURCES");
        assertThat(me(c)).isEqualTo(after);

        clock.advance(Duration.ofHours(1));
        assertThat(build(c, land, 2, "INFANTRY_BARRACKS").status()).isEqualTo(200);
        JsonNode t2 = c.post(path, Map.of("type", "INFANTRY", "tier", 2, "count", 5)).body();
        JsonNode soldiers = t2.at("/lands/0/soldiers");
        assertThat(soldiers.size()).isEqualTo(2);
        assertThat(soldiers.get(1).get("tier").asInt()).isEqualTo(2);
        assertThat(soldiers.get(1).get("count").asLong()).isEqualTo(5);
        clock.advance(Duration.ofHours(1));
        JsonNode more = c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 3)).body();
        assertThat(more.at("/lands/0/soldiers/0/count").asLong()).isEqualTo(13);
    }

    @Test
    void mutationsRequireAuthenticationAndCsrf() {
        ApiClient anon = client();
        anon.session();
        assertThat(anon.post("/api/lands", Map.of("cityId", "city-001")).status()).isEqualTo(401);
        ApiClient c = player("csrf");
        String home = me(c).at("/lands/0/cityId").asText();
        ApiClient.Response r = c.post("/api/leaders/recruit", Map.of("cityId", home), false);
        assertThat(r.status()).isEqualTo(403);
        assertThat(r.code()).isEqualTo("CSRF_INVALID");
        assertThat(me(c).get("leaders").size()).isZero();
    }
}
