package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;
import com.fourbanners.server.support.ApiClient;
import com.fourbanners.server.support.IntegrationTestBase;

class WorldApiTest extends IntegrationTestBase {

    @Test
    void seededWorldMatchesReferenceScenarioAndIsConnected() {
        JsonNode world = client().get("/api/world").body();
        JsonNode cities = world.get("cities");
        assertThat(cities.size()).isEqualTo(100);
        assertThat(world.get("countries").size()).isEqualTo(4);
        assertThat(world.at("/season/status").asText()).isEqualTo("ECONOMY_ALPHA");
        assertThat(world.at("/population/ai").asLong()).isZero();

        Map<Double, Integer> byMultiplier = new HashMap<>();
        Map<String, Integer> initialByCountry = new HashMap<>();
        Set<String> ids = new HashSet<>();
        Set<String> names = new HashSet<>();
        List<JsonNode> initial = new ArrayList<>();
        List<JsonNode> high = new ArrayList<>();
        for (JsonNode c : cities) {
            ids.add(c.get("id").asText());
            names.add(c.get("name").asText());
            assertThat(c.get("nameZh").asText()).isNotBlank();
            assertThat(c.get("x").asInt()).isBetween(0, 1600);
            assertThat(c.get("y").asInt()).isBetween(0, 1000);
            byMultiplier.merge(c.get("multiplier").asDouble(), 1, Integer::sum);
            if (c.get("initial").asBoolean()) {
                initial.add(c);
                initialByCountry.merge(c.get("countryId").asText(), 1, Integer::sum);
                assertThat(c.get("multiplier").asDouble()).isEqualTo(1.0);
            } else {
                assertThat(c.get("countryId").isNull()).isTrue();
                assertThat(c.get("neutralSoldiers").asInt()).isPositive();
            }
            if (c.get("multiplier").asDouble() == 3.0) {
                high.add(c);
            }
        }
        assertThat(ids).hasSize(100);
        assertThat(names).hasSize(100);
        assertThat(byMultiplier).containsEntry(1.0, 50).containsEntry(1.5, 40).containsEntry(3.0, 10);
        assertThat(byMultiplier).hasSize(3);
        assertThat(initial).hasSize(16);
        assertThat(initialByCountry).hasSize(4).allSatisfy((k, v) -> assertThat(v).isEqualTo(4));
        for (JsonNode country : world.get("countries")) {
            assertThat(country.get("cityCount").asInt()).isEqualTo(4);
            assertThat(country.get("nameZh").asText()).isNotBlank();
        }
        // High-value cities are interior: far from every starting city.
        for (JsonNode h : high) {
            for (JsonNode i : initial) {
                double d = Math.hypot(h.get("x").asInt() - i.get("x").asInt(), h.get("y").asInt() - i.get("y").asInt());
                assertThat(d).isGreaterThan(350);
            }
        }

        Map<String, List<String>> adj = new HashMap<>();
        for (String id : ids) {
            adj.put(id, new ArrayList<>());
        }
        for (JsonNode r : world.get("routes")) {
            String a = r.get("from").asText();
            String b = r.get("to").asText();
            assertThat(ids).contains(a, b);
            assertThat(a).isNotEqualTo(b);
            adj.get(a).add(b);
            adj.get(b).add(a);
        }
        Set<String> seen = new HashSet<>();
        Deque<String> queue = new ArrayDeque<>(List.of(cities.get(0).get("id").asText()));
        seen.addAll(queue);
        while (!queue.isEmpty()) {
            for (String n : adj.get(queue.poll())) {
                if (seen.add(n)) {
                    queue.add(n);
                }
            }
        }
        assertThat(seen).hasSize(100);
    }

    @Test
    void publicWorldNeverContainsPrivateEconomyAndCountsPlayers() {
        ApiClient p = player("pub");
        JsonNode me = p.get("/api/me").body();
        String countryId = me.at("/player/countryId").asText();
        String raw = client().get("/api/world").raw().body();
        assertThat(raw).doesNotContain("\"money\"").doesNotContain("\"wood\"").doesNotContain("\"production\"")
                .doesNotContain("\"lands\"").doesNotContain(me.at("/lands/0/id").asText());
        JsonNode world = client().get("/api/world").body();
        long total = 0;
        for (JsonNode c : world.get("countries")) {
            total += c.get("playerCount").asLong();
            if (c.get("id").asText().equals(countryId)) {
                assertThat(c.get("playerCount").asLong()).isPositive();
            }
        }
        assertThat(total).isEqualTo(world.at("/population/human").asLong() + world.at("/population/ai").asLong());
    }

    @Test
    void registrationBalancesCountriesAndStartsInAnInitialCity() {
        Map<String, Integer> before = playerCounts();
        int min = before.values().stream().min(Integer::compare).orElseThrow();
        ApiClient p = player("bal");
        JsonNode me = p.get("/api/me").body();
        String country = me.at("/player/countryId").asText();
        assertThat(before.get(country)).isEqualTo(min);
        String homeCity = me.at("/lands/0/cityId").asText();
        JsonNode world = client().get("/api/world").body();
        for (JsonNode c : world.get("cities")) {
            if (c.get("id").asText().equals(homeCity)) {
                assertThat(c.get("initial").asBoolean()).isTrue();
                assertThat(c.get("countryId").asText()).isEqualTo(country);
            }
        }
    }

    @Test
    void catalogListsAllBuildingsAndUnitTiers() {
        JsonNode cat = client().get("/api/catalog").body();
        assertThat(cat.get("buildings").size()).isEqualTo(9);
        assertThat(cat.get("units").size()).isEqualTo(12);
        Set<String> military = Set.of("INFANTRY_BARRACKS", "CAVALRY_BARRACKS", "ARCHERY_RANGE");
        Set<String> types = new HashSet<>();
        for (JsonNode b : cat.get("buildings")) {
            String type = b.get("type").asText();
            types.add(type);
            // Production buildings and barracks reach level 10; warehouse and technology stop at 4.
            boolean ten = !b.get("resource").isNull() || military.contains(type);
            assertThat(b.get("maxLevel").asInt()).as(type).isEqualTo(ten ? 10 : 4);
            assertThat(b.get("cost").has("money")).isTrue();
        }
        assertThat(types).contains("TECHNOLOGY", "WAREHOUSE", "INFANTRY_BARRACKS");
        // Bundled infantry costs: tiers 2 and 3 double the old values, tier 4 quadruples them.
        long[][] infantry = {{3, 2, 5}, {12, 10, 18}, {20, 20, 30}, {64, 72, 96}};
        for (JsonNode u : cat.get("units")) {
            if (u.get("type").asText().equals("INFANTRY")) {
                long[] expected = infantry[u.get("tier").asInt() - 1];
                assertThat(u.at("/cost/wood").asLong()).isEqualTo(expected[0]);
                assertThat(u.at("/cost/iron").asLong()).isEqualTo(expected[1]);
                assertThat(u.at("/cost/food").asLong()).isEqualTo(expected[2]);
                assertThat(u.get("building").asText()).isEqualTo("INFANTRY_BARRACKS");
            }
        }
        // Soldier-tier research configuration is public: four tiers with a cost and a duration.
        JsonNode tiers = cat.at("/invention/tiers");
        assertThat(tiers.isArray()).as("%s", cat).isTrue();
        assertThat(tiers.size()).isEqualTo(4);
        for (JsonNode t : tiers) {
            assertThat(t.get("cost").has("money")).isTrue();
            assertThat(t.get("seconds").asLong()).isNotNegative();
        }
        assertThat(tiers.at("/1/seconds").asLong()).isPositive();
        assertThat(tiers.at("/1/cost/money").asLong()).isPositive();
        assertThat(cat.at("/rules/militaryMaxLevel").asInt()).isEqualTo(10);
        assertThat(cat.at("/rules/trainingTimeFactorByTier").toString()).isEqualTo("[1,2,2,4]");
        assertThat(cat.get("maxLands").asInt()).isEqualTo(15);
        assertThat(cat.get("maxLeaders").asInt()).isEqualTo(20);
        assertThat(cat.get("recruitCooldownSeconds").asLong()).isPositive();
        assertThat(cat.get("revision").asLong()).isPositive();
        assertThat(cat.at("/rules/productionMultiplier").asDouble()).isPositive();
        assertThat(cat.at("/rules/travelSecondsPerRoute").size()).isEqualTo(3);
    }

    private Map<String, Integer> playerCounts() {
        Map<String, Integer> m = new HashMap<>();
        for (JsonNode c : client().get("/api/world").body().get("countries")) {
            m.put(c.get("id").asText(), c.get("playerCount").asInt());
        }
        return m;
    }
}
