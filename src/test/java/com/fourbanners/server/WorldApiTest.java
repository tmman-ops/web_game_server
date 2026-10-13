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
        assertThat(cities.size()).isEqualTo(200);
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
        assertThat(ids).hasSize(200);
        assertThat(names).hasSize(200);
        assertThat(byMultiplier).containsEntry(1.0, 100).containsEntry(1.5, 80).containsEntry(3.0, 20);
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
        assertThat(seen).hasSize(200);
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
        assertThat(cat.get("buildings").size()).isEqualTo(8);
        assertThat(cat.get("units").size()).isEqualTo(12);
        for (JsonNode b : cat.get("buildings")) {
            // Production buildings (with a resource) reach level 10; warehouse and barracks stop at 4.
            assertThat(b.get("maxLevel").asInt()).isEqualTo(b.get("resource").isNull() ? 4 : 10);
            assertThat(b.get("cost").has("money")).isTrue();
        }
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
