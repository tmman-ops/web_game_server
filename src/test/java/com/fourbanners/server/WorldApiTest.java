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
    void playerLevelsAndWorldRankingsUseAuthoritativeKills() {
        var a=player("rankA"); var b=player("rankB");
        var me=a.get("/api/me").body();
        long aId=me.at("/player/id").asLong(), bId=b.get("/api/me").body().at("/player/id").asLong();
        String country=me.at("/player/countryId").asText();
        jdbc.update("UPDATE player_state SET country_id=?,state=state || '{\"kills\":7500,\"level\":1}'::jsonb WHERE user_id=?",country,aId);
        jdbc.update("UPDATE player_state SET country_id=?,state=state || '{\"kills\":2499,\"level\":99}'::jsonb WHERE user_id=?",country,bId);
        long group=a.post("/api/alliances",Map.of("name","Rank test")).body().path("id").asLong();
        try {
            jdbc.update("UPDATE alliance SET kills=1234 WHERE id=?",group);
            var summaries=a.get("/api/players").body();
            String username=me.at("/player/username").asText();
            assertThat(summaries.findValues("username")).contains(com.fasterxml.jackson.databind.node.TextNode.valueOf(username));
            for(var p:summaries) {
                if(p.path("username").asText().equals(username)) assertThat(p.path("level").asInt()).isEqualTo(3);
                if(p.path("kills").asLong()==2499) assertThat(p.path("level").asInt()).isEqualTo(1);
            }
            var response=a.get("/api/rankings");
            assertThat(response.status()).isEqualTo(200);
            for(String kind:List.of("players","alliances","countries")) {
                long previous=Long.MAX_VALUE;
                for(var row:response.body().path(kind)) {
                    assertThat(row.path("kills").asLong()).isLessThanOrEqualTo(previous);
                    previous=row.path("kills").asLong();
                }
            }
            var ranks=response.body();
            assertThat(ranks.path("countries").size()).isEqualTo(4);
            for(var row:ranks.path("countries")) if(row.path("id").asText().equals(country)) {
                long total=jdbc.queryForObject("SELECT sum(coalesce((state->>'kills')::bigint,0)) FROM player_state WHERE country_id=?",Long.class,country);
                assertThat(row.path("kills").asLong()).isEqualTo(total).isGreaterThanOrEqualTo(9999);
            }
            assertThat(ranks.path("alliances").findValues("kills").stream().map(JsonNode::asLong).toList()).contains(1234L);
            var detail=a.get("/api/alliances/"+group);
            assertThat(detail.status()).isEqualTo(200);
            assertThat(detail.body().at("/members/0/kills").asLong()).isEqualTo(7500);
        } finally {
            jdbc.update("DELETE FROM alliance WHERE id=?",group);
            jdbc.update("UPDATE player_state SET state=state || '{\"kills\":0}'::jsonb WHERE user_id IN (?,?)",aId,bId);
        }
    }

    @Test
    void expansionPreservesExistingCitiesAndRoadsAcrossSeeds() {
        for (long seed : new long[] {0, 1, 42, 123456, -17, Long.MAX_VALUE}) {
            var original = com.fourbanners.server.world.WorldGenerator.generate(seed);
            var expanded = com.fourbanners.server.world.WorldGenerator.expand(original,seed);
            assertThat(expanded.cities()).hasSize(150).containsAll(original.cities());
            assertThat(expanded.routes()).containsAll(original.routes()).doesNotHaveDuplicates();
            // Adding only one road per new city would add no alternate paths.
            assertThat(expanded.routes().size()).isGreaterThan(original.routes().size()+50);
            assertThat(com.fourbanners.server.world.WorldGenerator.connected(expanded.cities(),expanded.routes())).isTrue();
            assertThat(expanded.cities().subList(100,150)).allSatisfy(c -> {
                assertThat(c.countryId()).isNull();
                assertThat(c.initial()).isFalse();
                assertThat(c.neutralSoldiers()).isPositive();
            });
            var guarded = com.fourbanners.server.world.WorldGenerator.rebalance(expanded,seed);
            assertThat(com.fourbanners.server.world.WorldGenerator.connected(guarded.cities(),guarded.routes())).isTrue();
            assertThat(guarded.cities().stream().filter(c->c.multiplier()==1).count()).isEqualTo(102);
            assertThat(guarded.cities().stream().filter(c->c.multiplier()==1.5).count()).isEqualTo(32);
            assertThat(guarded.cities().stream().filter(c->c.multiplier()==3).count()).isEqualTo(16);
            for (int q=0;q<4;q++) {
                final int region=q;
                var regional=guarded.cities().stream().filter(c->(c.x()>=800?1:0)+(c.y()>=500?2:0)==region).toList();
                assertThat(regional.stream().filter(c->c.multiplier()==3).count()).isEqualTo(4);
                assertThat(regional.stream().filter(c->c.multiplier()==1.5).count()).isEqualTo(8);
            }
            var upgraded=com.fourbanners.server.world.WorldGenerator.rebalance(guarded,seed,true);
            assertThat(upgraded.routes()).containsExactlyElementsOf(guarded.routes());
            var byId=guarded.cities().stream().collect(java.util.stream.Collectors.toMap(c->c.id(),c->c));
            Set<Integer> guardedRegions=new HashSet<>();
            for (var road:guarded.routes()) {
                var a=byId.get(road.from());var b=byId.get(road.to());
                if(a.initial() || b.initial()) {assertThat(a.multiplier()).isEqualTo(1);assertThat(b.multiplier()).isEqualTo(1);}
                int qa=(a.x()>=800?1:0)+(a.y()>=500?2:0),qb=(b.x()>=800?1:0)+(b.y()>=500?2:0);
                if(qa!=qb) {
                    assertThat(a.multiplier()).isEqualTo(1.5);assertThat(b.multiplier()).isEqualTo(1.5);
                    guardedRegions.add(qa);guardedRegions.add(qb);
                }
            }
            assertThat(guardedRegions).containsExactlyInAnyOrder(0,1,2,3);
        }
    }

    @Test
    void seededWorldMatchesReferenceScenarioAndIsConnected() {
        JsonNode world = client().get("/api/world").body();
        JsonNode cities = world.get("cities");
        assertThat(cities.size()).isEqualTo(150);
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
        assertThat(ids).hasSize(150);
        assertThat(names).hasSize(150);
        assertThat(byMultiplier).containsEntry(1.0, 102).containsEntry(1.5, 32).containsEntry(3.0, 16);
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
        assertThat(seen).hasSize(150);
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
        // Training prices include the threefold increase after the earlier one-fifth reduction.
        double[][] infantry = {{1.8, 1.2, 3}, {7.2, 6, 10.8}, {12, 12, 18}, {38.4, 43.2, 57.6}};
        for (JsonNode u : cat.get("units")) {
            if (u.get("type").asText().equals("INFANTRY")) {
                double[] expected = infantry[u.get("tier").asInt() - 1];
                assertThat(u.at("/cost/wood").asDouble()).isEqualTo(expected[0]);
                assertThat(u.at("/cost/iron").asDouble()).isEqualTo(expected[1]);
                assertThat(u.at("/cost/food").asDouble()).isEqualTo(expected[2]);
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
