package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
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

    private JsonNode catalogBuilding(String buildingType) {
        for (JsonNode b : client().get("/api/catalog").body().get("buildings")) {
            if (b.get("type").asText().equals(buildingType)) {
                return b;
            }
        }
        throw new AssertionError(buildingType);
    }

    private JsonNode cost(String buildingType) {
        return catalogBuilding(buildingType).get("cost");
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

    /** Advances the game clock until every pending job of the player is due, then returns /api/me. */
    private JsonNode waitForJobs(ApiClient c) {
        JsonNode me = me(c);
        Instant last = null;
        for (JsonNode j : me.get("jobs")) {
            Instant f = Instant.parse(j.get("finishesAt").asText());
            last = last == null || f.isAfter(last) ? f : last;
        }
        if (last != null && last.isAfter(clock.instant())) {
            clock.advance(Duration.between(clock.instant(), last));
        }
        return me(c);
    }

    /** Builds (waiting for income while unaffordable) and waits for completion. */
    private JsonNode buildAndWait(ApiClient c, String land, int slot, String type) {
        for (int attempt = 0; attempt < 100; attempt++) {
            ApiClient.Response r = build(c, land, slot, type);
            if (r.status() == 200) {
                return waitForJobs(c);
            }
            assertThat(r.code()).as("build %s@%d: %s", type, slot, r.body()).isEqualTo("INSUFFICIENT_RESOURCES");
            clock.advance(Duration.ofHours(6));
        }
        throw new AssertionError("never affordable");
    }

    private static JsonNode building(JsonNode land, int slot) {
        for (JsonNode b : land.get("buildings")) {
            if (b.get("slot").asInt() == slot) {
                return b;
            }
        }
        return null;
    }

    private Map<String, String> friendlyCities(JsonNode me) {
        String country = me.at("/player/countryId").asText();
        Map<String, String> m = new HashMap<>();
        for (JsonNode city : client().get("/api/world").body().get("cities")) {
            if (country.equals(city.get("countryId").asText(null))) {
                m.put(city.get("id").asText(), city.get("id").asText());
            }
        }
        return m;
    }

    private String otherFriendlyCity(JsonNode me) {
        String home = me.at("/lands/0/cityId").asText();
        return friendlyCities(me).keySet().stream().filter(id -> !id.equals(home)).sorted().findFirst().orElseThrow();
    }

    private int hops(String from, String to) {
        Map<String, List<String>> adj = new HashMap<>();
        for (JsonNode r : client().get("/api/world").body().get("routes")) {
            adj.computeIfAbsent(r.get("from").asText(), k -> new ArrayList<>()).add(r.get("to").asText());
            adj.computeIfAbsent(r.get("to").asText(), k -> new ArrayList<>()).add(r.get("from").asText());
        }
        Map<String, Integer> dist = new HashMap<>(Map.of(from, 0));
        Deque<String> q = new ArrayDeque<>(List.of(from));
        while (!q.isEmpty()) {
            String c = q.poll();
            for (String n : adj.getOrDefault(c, List.of())) {
                if (dist.putIfAbsent(n, dist.get(c) + 1) == null) {
                    q.add(n);
                }
            }
        }
        return dist.get(to);
    }

    @Test
    void newAccountGetsStarterLandAndPrivateState() {
        ApiClient c = player("start");
        JsonNode me = me(c);
        assertThat(me.at("/player/money").asLong()).isEqualTo(3000 + DAILY);
        assertThat(me.at("/player/level").asInt()).isEqualTo(1);
        assertThat(me.get("lands").size()).isEqualTo(1);
        JsonNode land = me.at("/lands/0");
        // Every land starts with 500 of each resource; the home land's starter adds nothing on top.
        assertThat(land.get("wood").asLong()).isEqualTo(500);
        assertThat(land.get("iron").asLong()).isEqualTo(500);
        assertThat(land.get("food").asLong()).isEqualTo(500);
        assertThat(land.get("capacity").asLong()).isEqualTo(4000);
        // Land defaults (lumberyard 5, iron mine 6, farm 9) plus the home starter (warehouse 0, market 10).
        assertThat(land.get("buildings").size()).isEqualTo(5);
        assertThat(building(land, 0).get("type").asText()).isEqualTo("WAREHOUSE");
        assertThat(building(land, 5).get("type").asText()).isEqualTo("LUMBERYARD");
        assertThat(building(land, 6).get("type").asText()).isEqualTo("IRON_MINE");
        assertThat(building(land, 9).get("type").asText()).isEqualTo("FARM");
        assertThat(building(land, 10).get("type").asText()).isEqualTo("MARKET");
        for (JsonNode b : land.get("buildings")) {
            assertThat(b.get("level").asInt()).isEqualTo(1);
        }
        assertThat(land.get("invented").isArray()).isTrue();
        assertThat(land.get("invented").size()).as("only tier 1 is known initially").isZero();
        // Default rules double every base rate (60 wood/h and 80 money/h at level 1).
        assertThat(land.at("/production/wood").asDouble()).isEqualTo(120);
        assertThat(land.at("/production/iron").asDouble()).isEqualTo(90);
        assertThat(land.at("/production/food").asDouble()).isEqualTo(120);
        assertThat(land.at("/production/money").asDouble()).isEqualTo(160);
        assertThat(me.get("leaders").size()).isZero();
        assertThat(me.get("recruitAvailableAt").isNull()).isTrue();
        assertThat(me.get("jobs").isArray()).isTrue();
        assertThat(me.get("jobs").size()).isZero();
    }

    @Test
    void buildIsTimedChargesUpfrontAndEnforcesRules() {
        ApiClient c = player("build");
        JsonNode before = me(c);
        String land = landId(before);
        JsonNode cost = cost("LUMBERYARD");
        Instant t0 = clock.instant();

        JsonNode after = build(c, land, 1, "LUMBERYARD").body();
        assertDeducted(before, after, cost, 1);
        assertThat(building(after.at("/lands/0"), 1)).as("not built until the job finishes").isNull();
        assertThat(after.get("jobs").size()).isEqualTo(1);
        JsonNode job = after.at("/jobs/0");
        assertThat(job.get("id").asText()).isNotBlank();
        assertThat(job.get("kind").asText()).isEqualTo("BUILD");
        assertThat(job.get("landId").asText()).isEqualTo(land);
        assertThat(job.get("targetLandId").isNull()).isTrue();
        assertThat(job.get("type").asText()).isEqualTo("LUMBERYARD");
        assertThat(job.get("slot").asInt()).isEqualTo(1);
        assertThat(job.get("targetLevel").asInt()).isEqualTo(1);
        assertThat(job.get("tier").isNull()).isTrue();
        assertThat(job.get("count").isNull()).isTrue();
        assertThat(job.get("wood").asLong()).isEqualTo(cost.get("wood").asLong());
        assertThat(job.get("iron").asLong()).isEqualTo(cost.get("iron").asLong());
        assertThat(job.get("food").asLong()).isEqualTo(cost.get("food").asLong());
        assertThat(job.get("moneyCost").asLong()).isEqualTo(cost.get("money").asLong());
        assertThat(Instant.parse(job.get("startedAt").asText())).isEqualTo(t0);
        assertThat(Instant.parse(job.get("finishesAt").asText())).isEqualTo(t0.plusSeconds(60));
        assertThat(job.get("status").asText()).isEqualTo("PENDING");

        // The same plot cannot start a second job, whatever the type; nothing is charged.
        assertThat(build(c, land, 1, "LUMBERYARD").code()).isEqualTo("BUILD_IN_PROGRESS");
        assertThat(build(c, land, 1, "FARM").code()).isEqualTo("BUILD_IN_PROGRESS");
        assertThat(me(c)).isEqualTo(after);

        clock.advance(Duration.ofSeconds(59));
        assertThat(building(me(c).at("/lands/0"), 1)).isNull();
        clock.advance(Duration.ofSeconds(1));
        JsonNode built = me(c);
        assertThat(building(built.at("/lands/0"), 1).get("level").asInt()).isEqualTo(1);
        assertThat(built.get("jobs").size()).isZero();
        // Completion is applied exactly once.
        assertThat(me(c)).isEqualTo(built);
        assertThat(me(c).at("/lands/0/buildings").size()).isEqualTo(6);

        JsonNode upgrade = build(c, land, 1, "LUMBERYARD").body();
        assertDeducted(built, upgrade, cost, 2);
        assertThat(upgrade.at("/jobs/0/targetLevel").asInt()).isEqualTo(2);
        assertThat(Instant.parse(upgrade.at("/jobs/0/finishesAt").asText())).isEqualTo(clock.instant().plusSeconds(120));
        assertThat(building(upgrade.at("/lands/0"), 1).get("level").asInt()).isEqualTo(1);

        assertThat(build(c, land, 5, "FARM").code()).isEqualTo("SLOT_OCCUPIED");
        assertThat(build(c, land, 20, "FARM").code()).isEqualTo("INVALID_SLOT");
        assertThat(build(c, land, -1, "FARM").code()).isEqualTo("INVALID_SLOT");
        assertThat(build(c, land, null, "FARM").code()).isEqualTo("INVALID_SLOT");
        assertThat(build(c, land, 2, "CASTLE").code()).isEqualTo("INVALID_BUILDING_TYPE");
        // A land has 20 plots (0..19).
        JsonNode lastSlot = build(c, land, 19, "FARM").body();
        assertThat(lastSlot.get("jobs").size()).isEqualTo(2);
        boolean slot19 = false;
        for (JsonNode j : lastSlot.get("jobs")) {
            slot19 |= j.get("slot").asInt() == 19 && j.get("type").asText().equals("FARM");
        }
        assertThat(slot19).isTrue();

        // A fresh land gets its own default stock and buildings; construction there spends that
        // land's stock, never the home land's.
        JsonNode expanded = c.post("/api/lands", Map.of("cityId", otherFriendlyCity(before))).body();
        JsonNode fresh = expanded.at("/lands/1");
        String freshId = fresh.get("id").asText();
        assertThat(fresh.get("wood").asLong()).isEqualTo(500);
        assertThat(fresh.get("iron").asLong()).isEqualTo(500);
        assertThat(fresh.get("food").asLong()).isEqualTo(500);
        assertThat(fresh.get("capacity").asLong()).isEqualTo(2000);
        assertThat(fresh.get("buildings").size()).isEqualTo(3);
        assertThat(building(fresh, 5).get("type").asText()).isEqualTo("LUMBERYARD");
        assertThat(building(fresh, 6).get("type").asText()).isEqualTo("IRON_MINE");
        assertThat(building(fresh, 9).get("type").asText()).isEqualTo("FARM");
        JsonNode freshBuild = build(c, freshId, 0, "LUMBERYARD").body();
        for (String r : List.of("wood", "iron", "food")) {
            assertThat(freshBuild.at("/lands/1/" + r).asLong()).as(r).isEqualTo(500 - cost.get(r).asLong());
            assertThat(freshBuild.at("/lands/0/" + r).asLong()).as(r).isEqualTo(expanded.at("/lands/0/" + r).asLong());
        }
        assertThat(freshBuild.at("/player/money").asLong())
                .isEqualTo(expanded.at("/player/money").asLong() - cost.get("money").asLong());
    }

    private static void assertDeducted(JsonNode before, JsonNode after, JsonNode cost, int factor) {
        assertThat(before.at("/player/money").asLong() - after.at("/player/money").asLong()).isEqualTo(cost.get("money").asLong() * factor);
        for (String r : List.of("wood", "iron", "food")) {
            assertThat(before.at("/lands/0/" + r).asLong() - after.at("/lands/0/" + r).asLong())
                    .as(r).isEqualTo(cost.get(r).asLong() * factor);
        }
    }

    @Test
    void differentPlotsBuildConcurrentlyAndProductionIsSegmentedAtCompletion() {
        ApiClient c = player("concur");
        String land = landId(me(c));
        assertThat(build(c, land, 1, "LUMBERYARD").status()).isEqualTo(200); // level 1, 60 s
        JsonNode queued = build(c, land, 6, "IRON_MINE").body();               // level 2, 120 s
        assertThat(queued.get("jobs").size()).isEqualTo(2);
        long wood0 = queued.at("/lands/0/wood").asLong();
        long iron0 = queued.at("/lands/0/iron").asLong();

        clock.advance(Duration.ofHours(1));
        JsonNode m = me(c);
        assertThat(m.get("jobs").size()).isZero();
        assertThat(building(m.at("/lands/0"), 1).get("level").asInt()).isEqualTo(1);
        assertThat(building(m.at("/lands/0"), 6).get("level").asInt()).isEqualTo(2);
        // Wood: old lumberyard 120/h for 1 h + new one 120/h from second 60 (118).
        assertThat(m.at("/lands/0/wood").asLong()).isEqualTo(wood0 + 120 + 118);
        // Iron: level 1 at 90/h for 120 s (3) + level 2 at 180/h for 3480 s (174).
        assertThat(m.at("/lands/0/iron").asLong()).isEqualTo(iron0 + 3 + 174);
        assertThat(m.at("/lands/0/production/wood").asDouble()).isEqualTo(240);
        assertThat(m.at("/lands/0/production/iron").asDouble()).isEqualTo(180);
    }

    @Test
    void productionBuildingsAndBarracksReachLevelTenOthersStopAtFour() {
        JsonNode catalogLumber = catalogBuilding("LUMBERYARD");
        assertThat(catalogLumber.get("maxLevel").asInt()).isEqualTo(10);
        assertThat(catalogLumber.get("baseProductionPerHour").asDouble()).isEqualTo(120);
        assertThat(catalogBuilding("MARKET").get("maxLevel").asInt()).isEqualTo(10);
        assertThat(catalogBuilding("WAREHOUSE").get("maxLevel").asInt()).isEqualTo(4);
        assertThat(catalogBuilding("TECHNOLOGY").get("maxLevel").asInt()).isEqualTo(4);
        assertThat(catalogBuilding("INFANTRY_BARRACKS").get("maxLevel").asInt()).isEqualTo(10);
        assertThat(catalogBuilding("CAVALRY_BARRACKS").get("maxLevel").asInt()).isEqualTo(10);
        assertThat(catalogBuilding("ARCHERY_RANGE").get("maxLevel").asInt()).isEqualTo(10);

        ApiClient c = player("maxlvl");
        String land = landId(me(c));
        JsonNode m = null;
        for (int level = 2; level <= 4; level++) {
            m = buildAndWait(c, land, 0, "WAREHOUSE");
        }
        assertThat(building(m.at("/lands/0"), 0).get("level").asInt()).isEqualTo(4);
        assertThat(build(c, land, 0, "WAREHOUSE").code()).isEqualTo("MAX_LEVEL_REACHED");
        for (int level = 2; level <= 10; level++) {
            m = buildAndWait(c, land, 5, "LUMBERYARD");
            assertThat(building(m.at("/lands/0"), 5).get("level").asInt()).isEqualTo(level);
        }
        assertThat(m.at("/lands/0/production/wood").asDouble()).isEqualTo(120 * 10);
        assertThat(build(c, land, 5, "LUMBERYARD").code()).isEqualTo("MAX_LEVEL_REACHED");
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
        assertThat(m1.at("/lands/0/wood").asLong()).isEqualTo(500 + 240);
        assertThat(m1.at("/lands/0/iron").asLong()).isEqualTo(500 + 180);
        assertThat(m1.at("/lands/0/food").asLong()).isEqualTo(500 + 240);
        assertThat(m1.at("/player/money").asLong())
                .isEqualTo(m0.at("/player/money").asLong() + 320 + DAILY * daysBetween(t0, t1));

        clock.advance(Duration.ofHours(1000));
        JsonNode m2 = me(c);
        Instant t2 = clock.instant();
        long cap = m2.at("/lands/0/capacity").asLong();
        assertThat(cap).isEqualTo(4000);
        assertThat(m2.at("/lands/0/wood").asLong()).isEqualTo(cap);
        assertThat(m2.at("/lands/0/iron").asLong()).isEqualTo(cap);
        assertThat(m2.at("/lands/0/food").asLong()).isEqualTo(cap);
        long expectedMoney = m1.at("/player/money").asLong() + 160 * 1000 + DAILY * daysBetween(t1, t2);
        assertThat(m2.at("/player/money").asLong()).isEqualTo(expectedMoney);
        assertThat(m2.at("/player/money").asLong()).isGreaterThan(cap);

        // Repeated reads at the same instant never re-credit production or daily money.
        assertThat(me(c)).isEqualTo(m2);
        assertThat(me(c)).isEqualTo(m2);
    }

    @Test
    void establishLandInFriendlyCitiesAndShipSuppliesOverRoutes() {
        ApiClient c = player("land");
        JsonNode m0 = me(c);
        String country = m0.at("/player/countryId").asText();
        String home = m0.at("/lands/0/cityId").asText();
        String friendly = otherFriendlyCity(m0);
        String neutral = null;
        for (JsonNode city : client().get("/api/world").body().get("cities")) {
            if (city.get("countryId").isNull() && neutral == null) {
                neutral = city.get("id").asText();
            }
        }
        assertThat(country).isNotBlank();
        long landCost = client().get("/api/catalog").body().get("landCost").asLong();

        JsonNode m1 = c.post("/api/lands", Map.of("cityId", friendly)).body();
        assertThat(m1.get("lands").size()).isEqualTo(2);
        assertThat(m1.at("/player/money").asLong()).isEqualTo(m0.at("/player/money").asLong() - landCost);
        JsonNode newLand = m1.at("/lands/1");
        assertThat(newLand.get("cityId").asText()).isEqualTo(friendly);
        // Every new land gets the land defaults, but never the home-only starter (no warehouse/market).
        assertThat(newLand.get("wood").asLong()).isEqualTo(500);
        assertThat(newLand.get("iron").asLong()).isEqualTo(500);
        assertThat(newLand.get("food").asLong()).isEqualTo(500);
        assertThat(newLand.get("buildings").size()).isEqualTo(3);
        assertThat(building(newLand, 5).get("type").asText()).isEqualTo("LUMBERYARD");
        assertThat(building(newLand, 6).get("type").asText()).isEqualTo("IRON_MINE");
        assertThat(building(newLand, 9).get("type").asText()).isEqualTo("FARM");
        assertThat(building(newLand, 0)).isNull();
        assertThat(building(newLand, 10)).isNull();
        assertThat(newLand.at("/production/money").asDouble()).isZero();
        assertThat(newLand.get("invented").size()).isZero();
        assertThat(m1.at("/lands/0/wood").asLong()).as("home stock untouched").isEqualTo(m0.at("/lands/0/wood").asLong());

        assertThat(c.post("/api/lands", Map.of("cityId", friendly)).code()).isEqualTo("LAND_ALREADY_IN_CITY");
        assertThat(c.post("/api/lands", Map.of("cityId", home)).code()).isEqualTo("LAND_ALREADY_IN_CITY");
        assertThat(c.post("/api/lands", Map.of("cityId", neutral)).code()).isEqualTo("CITY_NOT_FRIENDLY");
        assertThat(c.post("/api/lands", Map.of("cityId", "city-999")).code()).isEqualTo("CITY_NOT_FOUND");
        assertThat(me(c).get("lands").size()).isEqualTo(2);

        // Expansion must be usable without minting a second starter package.
        String destination = newLand.get("id").asText();
        String transferPath = "/api/lands/" + landId(m0) + "/transfer";
        int hops = hops(home, friendly);
        assertThat(hops).isPositive();
        Map<String, Object> supplies = Map.of("targetLandId", destination, "wood", 300, "iron", 100, "food", 50);
        ApiClient.Response sent = c.post(transferPath, supplies);
        assertThat(sent.status()).isEqualTo(200);
        JsonNode supplied = sent.body();
        // Supplies and the fee ceil(450 x 0.1) = 45 are charged when sent; nothing arrives yet.
        assertThat(supplied.at("/lands/0/wood").asLong()).isEqualTo(200);
        assertThat(supplied.at("/lands/0/iron").asLong()).isEqualTo(400);
        assertThat(supplied.at("/lands/0/food").asLong()).isEqualTo(450);
        assertThat(supplied.at("/lands/1/wood").asLong()).isEqualTo(500);
        assertThat(supplied.at("/player/money").asLong()).isEqualTo(m1.at("/player/money").asLong() - 45);
        JsonNode job = supplied.at("/jobs/0");
        assertThat(job.get("kind").asText()).isEqualTo("TRANSFER");
        assertThat(job.get("landId").asText()).isEqualTo(landId(m0));
        assertThat(job.get("targetLandId").asText()).isEqualTo(destination);
        assertThat(job.get("type").isNull()).isTrue();
        assertThat(job.get("slot").isNull()).isTrue();
        assertThat(job.get("wood").asLong()).isEqualTo(300);
        assertThat(job.get("iron").asLong()).isEqualTo(100);
        assertThat(job.get("food").asLong()).isEqualTo(50);
        assertThat(job.get("moneyCost").asLong()).isEqualTo(45);
        assertThat(Instant.parse(job.get("finishesAt").asText())).isEqualTo(clock.instant().plusSeconds(60L * hops));

        assertThat(c.post(transferPath, Map.of("targetLandId", destination, "wood", 201, "iron", 0, "food", 0)).code())
                .isEqualTo("INSUFFICIENT_RESOURCES");
        assertThat(c.post(transferPath, Map.of("targetLandId", destination, "wood", 2001, "iron", 0, "food", 0)).code())
                .isEqualTo("STORAGE_FULL");
        assertThat(c.post(transferPath, Map.of("targetLandId", destination, "wood", -1, "iron", 0, "food", 0)).code())
                .isEqualTo("INVALID_TRANSFER");
        assertThat(c.post(transferPath, Map.of("targetLandId", landId(m0), "wood", 1, "iron", 0, "food", 0)).code())
                .isEqualTo("INVALID_TRANSFER");
        assertThat(c.post(transferPath, Map.of("targetLandId", destination, "wood", 0.5, "iron", 0, "food", 0)).code())
                .isEqualTo("MALFORMED_REQUEST");
        ApiClient outsider = player("supply");
        assertThat(outsider.post(transferPath, supplies).code()).isEqualTo("LAND_NOT_FOUND");
        assertThat(c.post(transferPath, Map.of("targetLandId", landId(me(outsider)), "wood", 1, "iron", 0, "food", 0)).code())
                .isEqualTo("LAND_NOT_FOUND");
        assertThat(me(c)).isEqualTo(supplied);

        // The destination's own default buildings keep producing (120 wood, 90 iron, 120 food per hour).
        long transit = 60L * hops;
        clock.advance(Duration.ofSeconds(transit - 1));
        JsonNode inTransit = me(c);
        assertThat(inTransit.get("jobs").size()).isEqualTo(1);
        assertThat(inTransit.at("/lands/1/wood").asLong()).isEqualTo(500 + 120 * (transit - 1) / 3600);
        clock.advance(Duration.ofSeconds(1));
        JsonNode arrived = me(c);
        assertThat(arrived.get("jobs").size()).isZero();
        assertThat(arrived.at("/lands/1/wood").asLong()).isEqualTo(500 + 300 + 120 * transit / 3600);
        assertThat(arrived.at("/lands/1/iron").asLong()).isEqualTo(500 + 100 + 90 * transit / 3600);
        assertThat(arrived.at("/lands/1/food").asLong()).isEqualTo(500 + 50 + 120 * transit / 3600);
        assertThat(build(c, destination, 0, "LUMBERYARD").status()).isEqualTo(200);
    }

    @Test
    void arrivalWaitsForStorageInsteadOfDiscarding() {
        ApiClient c = player("wait");
        JsonNode m0 = me(c);
        String home = landId(m0);
        String friendly = otherFriendlyCity(m0);
        clock.advance(Duration.ofHours(20)); // home stock grows to 500 + 2400 = 2900 wood
        // The destination is founded afterwards with the 500-per-resource land defaults and keeps
        // producing 120 wood/h from its default lumberyard.
        JsonNode m1 = c.post("/api/lands", Map.of("cityId", friendly)).body();
        String dest = m1.at("/lands/1/id").asText();
        assertThat(m1.at("/lands/1/wood").asLong()).isEqualTo(500);
        assertThat(m1.at("/lands/1/capacity").asLong()).isEqualTo(2000);
        int hops = hops(m0.at("/lands/0/cityId").asText(), friendly);
        long transit = 60L * hops;
        long produced = 120 * transit / 3600;
        assertThat(1920 + produced).as("test assumes the final delivery fits").isLessThanOrEqualTo(2000);

        String path = "/api/lands/" + home + "/transfer";
        assertThat(c.post(path, Map.of("targetLandId", dest, "wood", 1000, "iron", 0, "food", 0)).status()).isEqualTo(200);
        JsonNode sent = c.post(path, Map.of("targetLandId", dest, "wood", 1000, "iron", 0, "food", 0)).body();
        long moneyAfterSend = sent.at("/player/money").asLong();

        clock.advance(Duration.ofSeconds(transit));
        JsonNode m2 = me(c);
        // The first shipment fits (1500 + production); the second would overflow, so it waits whole.
        assertThat(m2.at("/lands/1/wood").asLong()).isEqualTo(1500 + produced);
        assertThat(m2.get("jobs").size()).isEqualTo(1);
        assertThat(m2.at("/jobs/0/status").asText()).isEqualTo("WAITING_STORAGE");
        assertThat(m2.at("/jobs/0/wood").asLong()).isEqualTo(1000);
        assertThat(m2.at("/jobs/0/moneyCost").asLong()).isEqualTo(100);
        assertThat(m2.at("/player/money").asLong()).isGreaterThanOrEqualTo(moneyAfterSend);
        clock.advance(Duration.ofHours(1));
        JsonNode m3 = me(c);
        assertThat(m3.at("/lands/1/wood").asLong()).isEqualTo(1500 + produced + 120);
        assertThat(m3.at("/jobs/0/status").asText()).isEqualTo("WAITING_STORAGE");

        // Freeing space delivers the waiting shipment in full, in the same request.
        JsonNode m4 = c.post("/api/lands/" + dest + "/transfer", Map.of("targetLandId", home, "wood", 700, "iron", 0, "food", 0)).body();
        assertThat(m4.at("/lands/1/wood").asLong()).isEqualTo(1500 + produced + 120 - 700 + 1000);
        assertThat(m4.get("jobs").size()).isEqualTo(1);
        assertThat(m4.at("/jobs/0/targetLandId").asText()).isEqualTo(home);
        assertThat(m4.at("/jobs/0/status").asText()).isEqualTo("PENDING");
        assertThat(m4.at("/player/money").asLong()).isEqualTo(m3.at("/player/money").asLong() - 70);
    }

    @Test
    void recruitmentRespectsCityCooldownAndCost() {
        ApiClient c = player("recr");
        JsonNode m0 = me(c);
        String home = m0.at("/lands/0/cityId").asText();
        String otherFriendly = otherFriendlyCity(m0);
        JsonNode catalog = client().get("/api/catalog").body();
        long recruitCost = catalog.get("recruitCost").asLong();
        long cooldown = catalog.get("recruitCooldownSeconds").asLong();

        ApiClient.Response r1 = c.post("/api/leaders/recruit", Map.of("cityId", otherFriendly));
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
    void concurrentBuildsOnTheSamePlotQueueOnlyOne() throws Exception {
        ApiClient c = player("plotrace");
        JsonNode m0 = me(c);
        String land = landId(m0);
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Callable<ApiClient.Response>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                calls.add(() -> build(c, land, 3, "FARM"));
            }
            int ok = 0;
            for (Future<ApiClient.Response> f : pool.invokeAll(calls)) {
                ApiClient.Response r = f.get();
                if (r.status() == 200) {
                    ok++;
                } else {
                    assertThat(r.code()).isEqualTo("BUILD_IN_PROGRESS");
                }
            }
            assertThat(ok).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
        JsonNode m1 = me(c);
        assertThat(m1.get("jobs").size()).isEqualTo(1);
        assertThat(m1.at("/player/money").asLong()).isEqualTo(m0.at("/player/money").asLong() - cost("FARM").get("money").asLong());
    }

    @Test
    void trainingIsTimedSerializedPerTroopTypeAndChargedUpfront() {
        ApiClient c = player("train");
        String land = landId(me(c));
        String path = "/api/lands/" + land + "/train";

        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 10)).code()).isEqualTo("BARRACKS_REQUIRED");
        assertThat(build(c, land, 2, "INFANTRY_BARRACKS").status()).isEqualTo(200);
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 10)).code())
                .as("barracks still under construction").isEqualTo("BARRACKS_REQUIRED");
        JsonNode before = waitForJobs(c);
        Instant t0 = clock.instant();

        JsonNode after = c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 10)).body();
        assertThat(after.at("/lands/0/soldiers").size()).isZero();
        assertThat(before.at("/lands/0/wood").asLong() - after.at("/lands/0/wood").asLong()).isEqualTo(18);
        assertThat(before.at("/lands/0/iron").asLong() - after.at("/lands/0/iron").asLong()).isEqualTo(12);
        assertThat(before.at("/lands/0/food").asLong() - after.at("/lands/0/food").asLong()).isEqualTo(30);
        JsonNode job = after.at("/jobs/0");
        assertThat(job.get("kind").asText()).isEqualTo("TRAIN");
        assertThat(job.get("type").asText()).isEqualTo("INFANTRY");
        assertThat(job.get("tier").asInt()).isEqualTo(1);
        assertThat(job.get("count").asInt()).isEqualTo(10);
        assertThat(job.get("slot").isNull()).isTrue();
        assertThat(job.get("wood").asLong()).isEqualTo(18);
        assertThat(Instant.parse(job.get("startedAt").asText())).isEqualTo(t0);
        assertThat(Instant.parse(job.get("finishesAt").asText())).isEqualTo(t0.plusSeconds(50));

        // A second batch of the same troop type starts when the first finishes.
        JsonNode queued = c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 5)).body();
        JsonNode second = queued.at("/jobs/1");
        assertThat(Instant.parse(second.get("startedAt").asText())).isEqualTo(t0.plusSeconds(50));
        assertThat(Instant.parse(second.get("finishesAt").asText())).isEqualTo(t0.plusSeconds(75));

        // Tier 2 must be invented first; tier 3 additionally needs a level-10 barracks (checked first).
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 2, "count", 1)).code()).isEqualTo("INVENTION_REQUIRED");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 3, "count", 1)).code()).isEqualTo("BARRACKS_MAX_LEVEL_REQUIRED");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 4, "count", 1)).code()).isEqualTo("BARRACKS_MAX_LEVEL_REQUIRED");
        assertThat(c.post(path, Map.of("type", "CAVALRY", "tier", 1, "count", 1)).code()).isEqualTo("BARRACKS_REQUIRED");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 0)).code()).isEqualTo("INVALID_COUNT");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 1001)).code()).isEqualTo("INVALID_COUNT");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 5, "count", 1)).code()).isEqualTo("INVALID_TIER");
        assertThat(c.post(path, Map.of("type", "DRAGON", "tier", 1, "count", 1)).code()).isEqualTo("INVALID_UNIT_TYPE");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 1000)).code()).isEqualTo("INSUFFICIENT_RESOURCES");
        assertThat(me(c)).isEqualTo(queued);

        clock.advance(Duration.ofSeconds(50));
        JsonNode first = me(c);
        assertThat(first.at("/lands/0/soldiers/0/count").asLong()).isEqualTo(10);
        assertThat(first.get("jobs").size()).isEqualTo(1);
        clock.advance(Duration.ofSeconds(25));
        JsonNode both = me(c);
        assertThat(both.at("/lands/0/soldiers/0/count").asLong()).isEqualTo(15);
        assertThat(both.get("jobs").size()).isZero();

        // A higher barracks level speeds training up: ceil(5 s x 5 x 1 / level 2) = 13 s.
        buildAndWait(c, land, 2, "INFANTRY_BARRACKS");
        assertThat(c.post(path, Map.of("type", "INFANTRY", "tier", 2, "count", 1)).code())
                .as("barracks level does not unlock tiers").isEqualTo("INVENTION_REQUIRED");
        Instant t1 = clock.instant();
        JsonNode faster = c.post(path, Map.of("type", "INFANTRY", "tier", 1, "count", 5)).body();
        assertThat(Instant.parse(faster.at("/jobs/0/finishesAt").asText())).isEqualTo(t1.plusSeconds(13));
        JsonNode done = waitForJobs(c);
        JsonNode soldiers = done.at("/lands/0/soldiers");
        assertThat(soldiers.size()).isEqualTo(1);
        assertThat(soldiers.get(0).get("tier").asInt()).isEqualTo(1);
        assertThat(soldiers.get(0).get("count").asLong()).isEqualTo(20);
    }

    private static JsonNode inventionTier(JsonNode catalog, int tier) {
        JsonNode tiers = catalog.at("/invention/tiers");
        assertThat(tiers.isArray()).as("catalog exposes invention.tiers: %s", catalog).isTrue();
        assertThat(tiers.size()).isEqualTo(4);
        return tiers.get(tier - 1);
    }

    private static JsonNode unitCost(JsonNode catalog, String type, int tier) {
        for (JsonNode u : catalog.get("units")) {
            if (u.get("type").asText().equals(type) && u.get("tier").asInt() == tier) {
                return u.get("cost");
            }
        }
        throw new AssertionError(type + " " + tier);
    }

    private static void assertCharged(JsonNode before, JsonNode after, JsonNode cost, long factor) {
        assertThat(before.at("/player/money").asLong() - after.at("/player/money").asLong())
                .as("money").isEqualTo((long)Math.ceil(cost.get("money").asDouble() * factor - 1e-9));
        for (String r : List.of("wood", "iron", "food")) {
            assertThat(before.at("/lands/0/" + r).asLong() - after.at("/lands/0/" + r).asLong())
                    .as(r).isEqualTo((long)Math.ceil(cost.get(r).asDouble() * factor - 1e-9));
        }
    }

    @Test void fractionalTrainingCostRoundsOnceForTheBatch() {
        var c=player("fractional");String land=landId(me(c));
        assertThat(build(c,land,2,"INFANTRY_BARRACKS").status()).isEqualTo(200);
        var before=waitForJobs(c);
        var response=c.post("/api/lands/"+land+"/train",Map.of("type","INFANTRY","tier",1,"count",3));
        assertThat(response.status()).isEqualTo(200);
        var after=response.body();
        assertThat(before.at("/lands/0/wood").asLong()-after.at("/lands/0/wood").asLong()).isEqualTo(6);
        assertThat(before.at("/lands/0/iron").asLong()-after.at("/lands/0/iron").asLong()).isEqualTo(4);
        assertThat(before.at("/lands/0/food").asLong()-after.at("/lands/0/food").asLong()).isEqualTo(9);
    }

    private static List<String> invented(JsonNode me, int land) {
        List<String> out = new ArrayList<>();
        me.at("/lands/" + land + "/invented").forEach(n -> out.add(n.asText()));
        return out;
    }

    @Test
    void soldierTiersAreResearchedPerLandAtACompletedTechnologyBuilding() {
        JsonNode catalog = client().get("/api/catalog").body();
        JsonNode t2 = inventionTier(catalog, 2);
        JsonNode t3 = inventionTier(catalog, 3);
        ApiClient c = player("invent");
        JsonNode m0 = me(c);
        String land = landId(m0);
        String invent = "/api/lands/" + land + "/invent";
        String train = "/api/lands/" + land + "/train";

        // Validation and the technology requirement; nothing is charged.
        assertThat(c.post(invent, Map.of("type", "INFANTRY", "tier", 2)).code()).isEqualTo("TECHNOLOGY_REQUIRED");
        assertThat(c.post(invent, Map.of("type", "INFANTRY", "tier", 1)).code()).as("tier 1 is always known").isEqualTo("INVALID_TIER");
        assertThat(c.post(invent, Map.of("type", "INFANTRY", "tier", 5)).code()).isEqualTo("INVALID_TIER");
        assertThat(c.post(invent, Map.of("type", "DRAGON", "tier", 2)).code()).isEqualTo("INVALID_UNIT_TYPE");
        // Privacy: another player cannot research on (or probe) this land.
        ApiClient bob = player("invspy");
        ApiClient.Response foreign = bob.post(invent, Map.of("type", "INFANTRY", "tier", 2));
        assertThat(foreign.status()).isEqualTo(404);
        assertThat(foreign.code()).isEqualTo("LAND_NOT_FOUND");
        assertThat(me(c)).isEqualTo(m0);

        // The technology building must be completed, not merely queued.
        assertThat(build(c, land, 2, "INFANTRY_BARRACKS").status()).isEqualTo(200);
        assertThat(build(c, land, 3, "TECHNOLOGY").status()).isEqualTo(200);
        assertThat(c.post(invent, Map.of("type", "INFANTRY", "tier", 2)).code()).isEqualTo("TECHNOLOGY_REQUIRED");
        waitForJobs(c);
        // Tier 1 is known without research.
        assertThat(c.post(train, Map.of("type", "INFANTRY", "tier", 1, "count", 1)).status()).isEqualTo(200);
        assertThat(c.post(train, Map.of("type", "INFANTRY", "tier", 2, "count", 1)).code()).isEqualTo("INVENTION_REQUIRED");
        waitForJobs(c);
        buildAndWait(c, land, 3, "TECHNOLOGY");
        buildAndWait(c, land, 2, "INFANTRY_BARRACKS");
        JsonNode levels = buildAndWait(c, land, 2, "INFANTRY_BARRACKS");
        assertThat(building(levels.at("/lands/0"), 3).get("level").asInt()).isEqualTo(2);
        assertThat(building(levels.at("/lands/0"), 2).get("level").asInt()).isEqualTo(3);

        // Research is charged up front and takes ceil(seconds / technology level).
        clock.advance(Duration.ofHours(24));
        JsonNode before = me(c);
        Instant start = clock.instant();
        ApiClient.Response started = c.post(invent, Map.of("type", "INFANTRY", "tier", 2));
        assertThat(started.status()).as("%s", started.body()).isEqualTo(200);
        JsonNode pending = started.body();
        assertCharged(before, pending, t2.get("cost"), 1);
        assertThat(pending.get("jobs").size()).isEqualTo(1);
        JsonNode job = pending.at("/jobs/0");
        long t2Seconds = Math.ceilDiv(t2.get("seconds").asLong(), 2L);
        assertThat(job.get("kind").asText()).isEqualTo("INVENT");
        assertThat(job.get("landId").asText()).isEqualTo(land);
        assertThat(job.get("type").asText()).isEqualTo("INFANTRY");
        assertThat(job.get("tier").asInt()).isEqualTo(2);
        assertThat(job.get("slot").isNull()).isTrue();
        assertThat(job.get("count").isNull()).isTrue();
        assertThat(job.get("moneyCost").asLong()).isEqualTo(t2.at("/cost/money").asLong());
        assertThat(job.get("wood").asLong()).isEqualTo(t2.at("/cost/wood").asLong());
        assertThat(job.get("iron").asLong()).isEqualTo(t2.at("/cost/iron").asLong());
        assertThat(job.get("food").asLong()).isEqualTo(t2.at("/cost/food").asLong());
        assertThat(Instant.parse(job.get("startedAt").asText())).isEqualTo(start);
        assertThat(Instant.parse(job.get("finishesAt").asText())).isEqualTo(start.plusSeconds(t2Seconds));
        assertThat(invented(pending, 0)).isEmpty();

        // While pending: no duplicate research and the tier cannot be trained yet; nothing charged.
        ApiClient.Response dup = c.post(invent, Map.of("type", "INFANTRY", "tier", 2));
        assertThat(dup.status()).isEqualTo(409);
        assertThat(dup.code()).isEqualTo("INVENTION_IN_PROGRESS");
        assertThat(c.post(train, Map.of("type", "INFANTRY", "tier", 2, "count", 1)).code()).isEqualTo("INVENTION_REQUIRED");
        assertThat(me(c)).isEqualTo(pending);

        clock.advance(Duration.ofSeconds(t2Seconds - 1));
        JsonNode almost = me(c);
        assertThat(invented(almost, 0)).isEmpty();
        assertThat(almost.get("jobs").size()).isEqualTo(1);
        clock.advance(Duration.ofSeconds(1));
        JsonNode researched = me(c);
        assertThat(researched.get("jobs").size()).isZero();
        assertThat(invented(researched, 0)).containsExactly("INFANTRY:2");
        assertThat(me(c)).as("completion applied once").isEqualTo(researched);
        ApiClient.Response again = c.post(invent, Map.of("type", "INFANTRY", "tier", 2));
        assertThat(again.code()).isEqualTo("ALREADY_INVENTED");
        assertThat(me(c)).isEqualTo(researched);

        // Tier 2 trains at the bundled cost; time = ceil(5 s x 5 x 2 / barracks level 3) = 17 s.
        Instant trainStart = clock.instant();
        JsonNode trained = c.post(train, Map.of("type", "INFANTRY", "tier", 2, "count", 5)).body();
        assertCharged(researched, trained, unitCost(catalog, "INFANTRY", 2), 5);
        assertThat(trained.at("/jobs/0/tier").asInt()).isEqualTo(2);
        assertThat(Instant.parse(trained.at("/jobs/0/finishesAt").asText())).isEqualTo(trainStart.plusSeconds(17));
        JsonNode withT2 = waitForJobs(c);
        boolean hasT2 = false;
        for (JsonNode st : withT2.at("/lands/0/soldiers")) {
            hasT2 |= st.get("tier").asInt() == 2 && st.get("count").asLong() == 5;
        }
        assertThat(hasT2).isTrue();

        // Tier 3 needs both its invention and a level-10 barracks.
        assertThat(c.post(train, Map.of("type", "INFANTRY", "tier", 3, "count", 1)).code()).isEqualTo("BARRACKS_MAX_LEVEL_REQUIRED");
        clock.advance(Duration.ofHours(24));
        JsonNode beforeT3 = me(c);
        JsonNode t3Pending = c.post(invent, Map.of("type", "INFANTRY", "tier", 3)).body();
        assertCharged(beforeT3, t3Pending, t3.get("cost"), 1);
        assertThat(Instant.parse(t3Pending.at("/jobs/0/finishesAt").asText()))
                .isEqualTo(clock.instant().plusSeconds(Math.ceilDiv(t3.get("seconds").asLong(), 2L)));
        JsonNode t3Done = waitForJobs(c);
        assertThat(invented(t3Done, 0)).containsExactly("INFANTRY:2", "INFANTRY:3");
        assertThat(c.post(train, Map.of("type", "INFANTRY", "tier", 3, "count", 1)).code())
                .as("invention alone is not enough").isEqualTo("BARRACKS_MAX_LEVEL_REQUIRED");
        JsonNode maxed = null;
        for (int level = 4; level <= 10; level++) {
            maxed = buildAndWait(c, land, 2, "INFANTRY_BARRACKS");
        }
        assertThat(building(maxed.at("/lands/0"), 2).get("level").asInt()).isEqualTo(10);
        assertThat(c.post(train, Map.of("type", "INFANTRY", "tier", 4, "count", 1)).code()).isEqualTo("INVENTION_REQUIRED");
        assertThat(c.post(train, Map.of("type", "ARCHER", "tier", 2, "count", 1)).code()).isEqualTo("BARRACKS_REQUIRED");
        Instant t3Start = clock.instant();
        JsonNode elite = c.post(train, Map.of("type", "INFANTRY", "tier", 3, "count", 2)).body();
        assertCharged(maxed, elite, unitCost(catalog, "INFANTRY", 3), 2);
        // ceil(5 s x 2 x 2 / level 10) = 2 s.
        assertThat(Instant.parse(elite.at("/jobs/0/finishesAt").asText())).isEqualTo(t3Start.plusSeconds(2));

        // Research belongs to the land: a new land knows nothing and has no technology building.
        clock.advance(Duration.ofHours(12));
        JsonNode expanded = c.post("/api/lands", Map.of("cityId", otherFriendlyCity(m0))).body();
        String second = expanded.at("/lands/1/id").asText();
        assertThat(invented(expanded, 1)).isEmpty();
        assertThat(invented(expanded, 0)).containsExactly("INFANTRY:2", "INFANTRY:3");
        assertThat(c.post("/api/lands/" + second + "/invent", Map.of("type", "INFANTRY", "tier", 2)).code())
                .isEqualTo("TECHNOLOGY_REQUIRED");

        // Research progress never leaks to other players or the public map.
        assertThat(me(bob).toString()).doesNotContain(land).doesNotContain("INFANTRY:2");
        assertThat(client().get("/api/world").raw().body()).doesNotContain("invented").doesNotContain("INFANTRY:2");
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
