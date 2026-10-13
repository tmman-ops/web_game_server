package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.support.ApiClient;
import com.fourbanners.server.support.IntegrationTestBase;
import com.fourbanners.server.world.CityArmy;
import com.fourbanners.server.world.CityArmyService;

class CityArmyApiTest extends IntegrationTestBase {
    @Autowired CityArmyService armies;
    @Autowired ObjectMapper mapper;

    @Test
    void chosenCountryAndStableNeutralDeployment() {
        ApiClient c = client();
        JsonNode world = c.get("/api/world").body();
        String country = world.at("/countries/3/id").asText();
        c.session();
        String name = uniqueName("choice");
        assertThat(c.post("/api/auth/register", Map.of("username", name, "password", PASSWORD,
                "countryId", "missing")).code()).isEqualTo("INVALID_COUNTRY");
        assertThat(c.post("/api/auth/register", Map.of("username", name, "password", PASSWORD,
                "countryId", country)).status()).isEqualTo(200);
        assertThat(c.get("/api/me").body().at("/player/countryId").asText()).isEqualTo(country);
        JsonNode city = null;
        for (JsonNode candidate : world.get("cities")) {
            if (candidate.get("countryId").isNull()) { city = candidate; break; }
        }
        String path = "/api/cities/" + city.get("id").asText() + "/battlefield";
        JsonNode field = c.get(path).body();
        assertThat(field.get("size").asInt()).isEqualTo(25);
        assertThat(field.get("armies")).hasSize(10);
        int normal = 0, elite = 0, command = 0, soldiers = 0;
        HashSet<String> positions = new HashSet<>();
        for (JsonNode army : field.get("armies")) {
            switch (army.get("classification").asText()) {
                case "NORMAL" -> normal++;
                case "ELITE" -> elite++;
                case "COMMAND" -> command++;
            }
            positions.add(army.get("x") + ":" + army.get("y"));
            for (JsonNode slot : army.get("slots")) soldiers += slot.get("count").asInt();
        }
        assertThat(List.of(normal, elite, command)).containsExactly(6, 3, 1);
        assertThat(soldiers).isEqualTo(city.get("neutralSoldiers").asInt());
        assertThat(positions).hasSize(10);
        assertThat(c.get(path).body()).isEqualTo(field);
    }

    @Test
    void formationReservesSoldiersAndLeaderUntilTimedMovementAndDisbandComplete() {
        ApiClient c = player("formation");
        JsonNode me = c.get("/api/me").body();
        String land = me.at("/lands/0/id").asText();
        String home = me.at("/lands/0/cityId").asText();
        assertThat(c.post("/api/leaders/recruit", Map.of("cityId", home)).status()).isEqualTo(200);
        String leader = c.get("/api/me").body().at("/leaders/0/id").asText();
        assertThat(c.post("/api/lands/" + land + "/build", Map.of("slot", 2, "type", "INFANTRY_BARRACKS")).status()).isEqualTo(200);
        clock.advance(Duration.ofSeconds(60));
        assertThat(c.post("/api/lands/" + land + "/train", Map.of("type", "INFANTRY", "tier", 1, "count", 7)).status()).isEqualTo(200);
        clock.advance(Duration.ofSeconds(14));
        Map<String, Object> formation = Map.of("landId", land, "leaderId", leader, "type", "INFANTRY",
                "slots", List.of(Map.of("tier", 1, "count", 2), Map.of("tier", 1, "count", 5)),
                "food", 0, "x", 3, "y", 7);
        ApiClient.Response formed = c.post("/api/armies", formation);
        assertThat(formed.status()).as(formed.body().toString()).isEqualTo(200);
        String army = formed.body().at("/0/id").asText();
        assertThat(c.get("/api/me").body().at("/lands/0/soldiers")).isEmpty();
        assertThat(c.post("/api/armies", formation).code()).isEqualTo("LEADER_BUSY");
        ApiClient other = player("outsider");
        assertThat(other.post("/api/armies/" + army + "/position", Map.of("x", 4, "y", 9)).status()).isEqualTo(404);
        assertThat(c.post("/api/armies/" + army + "/position", Map.of("x", 25, "y", 9)).code()).isEqualTo("INVALID_POSITION");
        assertThat(c.post("/api/armies/" + army + "/position", Map.of("x", 4, "y", 9)).status()).isEqualTo(200);
        clock.advance(Duration.ofMillis(1499));
        assertThat(c.post("/api/armies/" + army + "/disband", Map.of("landId", land)).code()).isEqualTo("ARMY_MOVING");
        clock.advance(Duration.ofMillis(1));
        JsonNode arrived = c.get("/api/armies").body().get(0);
        assertThat(arrived.get("x").asInt()).isEqualTo(4);
        assertThat(arrived.get("y").asInt()).isEqualTo(9);
        assertThat(c.post("/api/armies/" + army + "/disband", Map.of("landId", land)).status()).isEqualTo(200);
        assertThat(c.get("/api/me").body().at("/lands/0/soldiers/0/count").asInt()).isEqualTo(7);
        ApiClient.Response reformed = c.post("/api/armies", formation);
        assertThat(reformed.status()).isEqualTo(200);
        army = reformed.body().at("/0/id").asText();
        JsonNode world = c.get("/api/world").body();
        String destination = null;
        String country = me.at("/player/countryId").asText();
        for (JsonNode route : world.get("routes")) {
            String from = route.get("from").asText(), to = route.get("to").asText();
            String next = from.equals(home) ? to : to.equals(home) ? from : null;
            if (next == null) continue;
            for (JsonNode city : world.get("cities")) {
                if (city.get("id").asText().equals(next) && city.get("countryId").asText().equals(country)) destination = next;
            }
        }
        assertThat(destination).isNotNull();
        assertThat(c.post("/api/armies/" + army + "/march", Map.of("cityId", destination)).status()).isEqualTo(200);
        clock.advance(Duration.ofSeconds(119));
        assertThat(c.get("/api/cities/" + destination + "/battlefield").body().get("armies")).isEmpty();
        assertThat(c.post("/api/armies/" + army + "/disband", Map.of("landId", land)).code()).isEqualTo("ARMY_MOVING");
        clock.advance(Duration.ofSeconds(1));
        JsonNode field = c.get("/api/cities/" + destination + "/battlefield").body();
        assertThat(field.get("armies")).hasSize(1);
        assertThat(c.get("/api/cities/" + home + "/battlefield").body().get("armies")).isEmpty();
        JsonNode gate = null;
        for (JsonNode candidate : field.get("gates")) if (candidate.get("id").asText().equals(home)) gate = candidate;
        assertThat(field.at("/armies/0/x")).isEqualTo(gate.get("x"));
        assertThat(field.at("/armies/0/y")).isEqualTo(gate.get("y"));
        assertThat(c.post("/api/armies/" + army + "/position", Map.of("x", 2, "y", 3)).status()).isEqualTo(200);
        assertThat(c.get("/api/armies").body().at("/0/cityId").asText()).isEqualTo(destination);
    }

    @Test
    void publicMovementsExcludeArmiesAtOrPastTheirArrivalDeadline() throws Exception {
        ApiClient c = player("moveDue");
        JsonNode me = c.get("/api/me").body();
        long userId = me.at("/player/id").asLong();
        String cityId = me.at("/lands/0/cityId").asText();
        Instant now = clock.instant();
        CityArmy arrived = movingArmy(userId, cityId, now);
        CityArmy moving = movingArmy(userId, cityId, now.plusSeconds(1));
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",
                arrived.id, userId, arrived.leaderId, cityId, mapper.writeValueAsString(arrived));
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",
                moving.id, userId, moving.leaderId, cityId, mapper.writeValueAsString(moving));

        assertThat(armies.publicMovements()).extracting(a -> a.id).containsExactly(moving.id);
        clock.advance(Duration.ofSeconds(1));
        assertThat(armies.publicMovements()).isEmpty();
    }

    private static CityArmy movingArmy(long userId, String cityId, Instant arrivesAt) {
        CityArmy army = new CityArmy();
        army.id = UUID.randomUUID().toString();
        army.ownerId = Long.toString(userId);
        army.leaderId = UUID.randomUUID().toString();
        army.cityId = cityId;
        army.destinationCityId = cityId;
        army.departsAt = arrivesAt.minusSeconds(1);
        army.arrivesAt = arrivesAt;
        return army;
    }
}
