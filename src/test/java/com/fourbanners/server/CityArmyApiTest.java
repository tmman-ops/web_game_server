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
    @Autowired com.fourbanners.server.battle.BattleService battles;

    @Test
    void editingArmyExchangesLocalReservesAtomicallyAndPreservesEmptySlots() throws Exception {
        var c = player("supplies");
        var me = c.get("/api/me").body();
        long user = me.at("/player/id").asLong();
        String home = me.at("/lands/0/cityId").asText(), land = me.at("/lands/0/id").asText();
        assertThat(c.post("/api/leaders/recruit", Map.of("cityId", home)).status()).isEqualTo(200);
        var state = mapper.readValue(jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?", String.class, user),
                com.fourbanners.server.economy.PlayerState.class);
        state.lands.getFirst().food = 100;
        state.lands.getFirst().soldiers = new java.util.ArrayList<>(List.of(
                new com.fourbanners.server.economy.PlayerState.SoldierStack("INFANTRY", 1, 14),
                new com.fourbanners.server.economy.PlayerState.SoldierStack("INFANTRY", 2, 9)));
        jdbc.update("UPDATE player_state SET state=?::jsonb WHERE user_id=?", mapper.writeValueAsString(state), user);
        var formed = c.post("/api/armies", Map.of("landId",land,"leaderId",state.leaders.getFirst().id,"type","INFANTRY",
                "slots",List.of(new CityArmy.Slot(1,3),new CityArmy.Slot(2,2)),"food",10,"x",3,"y",7));
        assertThat(formed.status()).isEqualTo(200);
        String id = formed.body().at("/0/id").asText(), path = "/api/armies/"+id+"/supplies";
        var slots = List.of(new CityArmy.Slot(1,5),new CityArmy.Slot(1,0),new CityArmy.Slot(2,4),new CityArmy.Slot(1,2),new CityArmy.Slot(1,0));
        var request = Map.of("landId",land,"slots",slots,"food",17.5);
        assertThat(player("supplyOther").post(path,request).status()).isEqualTo(404);
        var edited = c.post(path,request);
        assertThat(edited.status()).as(edited.body().toString()).isEqualTo(200);
        var army = edited.body().get(0);
        for (String key : List.of("id","leaderId","type","cityId","x","y","leadership","stationedAt"))
            assertThat(army.get(key)).as(key).isEqualTo(formed.body().get(0).get(key));
        assertThat(mapper.treeToValue(army.get("slots"), CityArmy.Slot[].class)).containsExactlyElementsOf(slots);
        assertThat(army.get("food").asDouble()).isEqualTo(17.5);
        var after = c.get("/api/me").body();
        assertThat(after.at("/lands/0/food").asLong()).isEqualTo(82); // Public balances display whole units.
        assertThat(jdbc.queryForObject("SELECT (state#>>'{lands,0,food}')::numeric FROM player_state WHERE user_id=?", Double.class, user)).isEqualTo(82.5);
        assertThat(after.at("/lands/0/soldiers/0/count").asLong()).isEqualTo(7);
        assertThat(after.at("/lands/0/soldiers/1/count").asLong()).isEqualTo(5);
        // Repeating the desired state must not deduct anything twice.
        assertThat(c.post(path,request).status()).isEqualTo(200);
        assertThat(c.get("/api/me").body()).isEqualTo(after);
        assertThat(c.post(path,Map.of("landId",land,"slots",slots,"food",101)).code()).isEqualTo("INSUFFICIENT_RESOURCES");
        var tooMany = List.of(new CityArmy.Slot(1,1),new CityArmy.Slot(2,10),new CityArmy.Slot(1,0),new CityArmy.Slot(1,0),new CityArmy.Slot(1,0));
        assertThat(c.post(path,Map.of("landId",land,"slots",tooMany,"food",0)).code()).isEqualTo("INSUFFICIENT_SOLDIERS");
        var overCapacity = List.of(new CityArmy.Slot(1,100000),new CityArmy.Slot(1,0),new CityArmy.Slot(1,0),new CityArmy.Slot(1,0),new CityArmy.Slot(1,0));
        assertThat(c.post(path,Map.of("landId",land,"slots",overCapacity,"food",0)).code()).isEqualTo("LEADERSHIP_LIMIT");
        assertThat(c.get("/api/me").body()).isEqualTo(after);
        assertThat(c.get("/api/armies").body().get(0)).isEqualTo(army);
        assertThat(c.post(path,Map.of("landId",land,"slots",slots,"food",2.25)).status()).isEqualTo(200);
        assertThat(c.get("/api/me").body().at("/lands/0/food").asLong()).isEqualTo(97);
        assertThat(jdbc.queryForObject("SELECT (state#>>'{lands,0,food}')::numeric FROM player_state WHERE user_id=?", Double.class, user)).isEqualTo(97.75);
        assertThat(c.post("/api/armies/"+id+"/position",Map.of("x",4,"y",7)).status()).isEqualTo(200);
        assertThat(c.post(path,request).code()).isEqualTo("ARMY_MOVING");
        clock.advance(Duration.ofSeconds(1));
        jdbc.update("INSERT INTO battle(city_id,status) VALUES (?,'RUNNING')",home);
        try { assertThat(c.post(path,request).code()).isEqualTo("ARMY_IN_BATTLE"); }
        finally { jdbc.update("DELETE FROM battle WHERE city_id=? AND status='RUNNING'",home); }
    }

    @Test
    void waitingArmyDefendsAndCancelsItsFutureDeparture() throws Exception {
        ApiClient c=player("waiting");var me=c.get("/api/me").body();
        long user=me.at("/player/id").asLong();String home=me.at("/lands/0/cityId").asText();
        var waiting=movingArmy(user,home,clock.instant().plusSeconds(120));
        waiting.departsAt=clock.instant().plusSeconds(60);
        waiting.countryId=me.at("/player/countryId").asText();waiting.type="CAVALRY";waiting.name="Waiting";
        waiting.slots=List.of(new CityArmy.Slot(1,100));waiting.food=100;waiting.attack=50;waiting.speed=50;
        var enemy=movingArmy(user,home,clock.instant());enemy.arrivesAt=null;enemy.departsAt=null;enemy.destinationCityId=null;
        enemy.countryId="enemy";enemy.type="INFANTRY";enemy.name="Invader";enemy.food=100;enemy.attack=50;enemy.speed=50;
        enemy.slots=List.of(new CityArmy.Slot(1,100));
        for(var a:List.of(waiting,enemy)) jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,user,a.leaderId,home,mapper.writeValueAsString(a));
        battles.startIfNeeded(home);
        assertThat(battles.latest(home).roster()).extracting(a->a.id).contains(waiting.id);
        var saved=armies.own(user).stream().filter(a->a.id.equals(waiting.id)).findFirst().orElseThrow();
        assertThat(saved.destinationCityId).isNull();assertThat(saved.departsAt).isNull();assertThat(saved.arrivesAt).isNull();
    }

    @Test
    void coordinatedAttackIsAtomicAndFasterArmiesWaitAtHome() throws Exception {
        ApiClient c=player("batch");var me=c.get("/api/me").body();
        long user=me.at("/player/id").asLong();String home=me.at("/lands/0/cityId").asText();
        String target=null;
        for (var r:c.get("/api/world").body().get("routes")) {
            if(r.get("from").asText().equals(home)) {target=r.get("to").asText();break;}
            if(r.get("to").asText().equals(home)) {target=r.get("from").asText();break;}
        }
        var slow=movingArmy(user,home,clock.instant());var fast=movingArmy(user,home,clock.instant());
        for(var a:List.of(slow,fast)) {
            a.arrivesAt=null;a.departsAt=null;a.destinationCityId=null;
            a.countryId=me.at("/player/countryId").asText();a.type=a==slow?"INFANTRY":"CAVALRY";
            a.slots=List.of(new CityArmy.Slot(1,100));
            jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,user,a.leaderId,home,mapper.writeValueAsString(a));
        }
        var request=Map.of("armyIds",List.of(slow.id,fast.id),"cityId",target);
        var preview=c.post("/api/armies/attack-plan",request);
        assertThat(preview.status()).isEqualTo(200);
        assertThat(armies.own(user)).allSatisfy(a->assertThat(a.arrivesAt).isNull());
        assertThat(c.post("/api/armies/attack-batch",Map.of("armyIds",List.of(slow.id,UUID.randomUUID().toString()),"cityId",target)).status()).isEqualTo(404);
        assertThat(armies.own(user)).allSatisfy(a->assertThat(a.arrivesAt).isNull());
        assertThat(player("batchOther").post("/api/armies/attack-batch",request).status()).isEqualTo(404);
        var submitted=c.post("/api/armies/attack-batch",request);
        assertThat(submitted.status()).isEqualTo(200);
        assertThat(submitted.body()).isEqualTo(preview.body());
        assertThat(submitted.body().at("/arrivesAt").asText()).isEqualTo(clock.instant().plusSeconds(120).toString());
        assertThat(submitted.body().at("/departures/0/departsAt").asText()).isEqualTo(clock.instant().toString());
        assertThat(submitted.body().at("/departures/1/departsAt").asText()).isEqualTo(clock.instant().plusSeconds(60).toString());
        assertThat(armies.city(home).armies()).extracting(a->a.id).contains(fast.id).doesNotContain(slow.id);
        assertThat(c.post("/api/armies/attack-batch",request).code()).isEqualTo("ARMY_MOVING");
        clock.advance(Duration.ofSeconds(59));
        assertThat(armies.city(home).armies()).extracting(a->a.id).contains(fast.id);
        clock.advance(Duration.ofSeconds(1));
        assertThat(armies.city(home).armies()).extracting(a->a.id).doesNotContain(fast.id,slow.id);
        clock.advance(Duration.ofSeconds(59));
        assertThat(armies.city(target).armies()).extracting(a->a.id).doesNotContain(fast.id,slow.id);
        clock.advance(Duration.ofSeconds(1));
        assertThat(armies.city(target).armies()).extracting(a->a.id).contains(fast.id,slow.id);
    }

    @Test
    void remoteDispatchPersistsEachLegAndStopsWhenAnIntermediateCityIsLost() throws Exception {
        var c=player("remote");var me=c.get("/api/me").body();
        long user=me.at("/player/id").asLong();String home=me.at("/lands/0/cityId").asText();
        String country=me.at("/player/countryId").asText();
        var map=c.get("/api/world").body();var roads=map.get("routes");
        var peaceful=new HashSet<String>();
        for(var city:map.get("cities"))if(!city.get("battleActive").asBoolean())peaceful.add(city.get("id").asText());
        var neighbors=new HashSet<String>();
        for(var r:roads) {
            if(r.get("from").asText().equals(home))neighbors.add(r.get("to").asText());
            if(r.get("to").asText().equals(home))neighbors.add(r.get("from").asText());
        }
        String via=null,target=null;
        for(var r:roads) {
            String from=r.get("from").asText(),to=r.get("to").asText();
            if(neighbors.contains(to)){String swap=from;from=to;to=swap;}
            if(neighbors.contains(from)&&!neighbors.contains(to)&&!to.equals(home)&&peaceful.contains(from)&&peaceful.contains(to)){via=from;target=to;break;}
        }
        assertThat(via).isNotNull();assertThat(target).isNotNull();
        String original=jdbc.queryForObject("SELECT country_id FROM city WHERE id=?",String.class,via);
        var slow=movingArmy(user,home,clock.instant());var fast=movingArmy(user,home,clock.instant());
        for(var a:List.of(slow,fast)) {
            a.arrivesAt=null;a.departsAt=null;a.destinationCityId=null;a.countryId=country;
            a.type=a==slow?"INFANTRY":"CAVALRY";a.slots=List.of(new CityArmy.Slot(1,100));
            jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,user,a.leaderId,home,mapper.writeValueAsString(a));
        }
        var request=Map.of("armyIds",List.of(slow.id,fast.id),"cityId",target);
        try {
            jdbc.update("UPDATE city SET country_id=? WHERE id=?",country,via);
            Instant start=clock.instant();
            var preview=c.post("/api/armies/attack-plan",request);
            assertThat(preview.status()).as(preview.body().toString()).isEqualTo(200);
            assertThat(preview.body().at("/arrivesAt").asText()).isEqualTo(start.plusSeconds(240).toString());
            assertThat(preview.body().at("/departures/1/departsAt").asText()).isEqualTo(start.plusSeconds(120).toString());
            assertThat(armies.own(user)).allSatisfy(a->assertThat(a.arrivesAt).isNull());
            assertThat(c.post("/api/armies/attack-batch",request).body()).isEqualTo(preview.body());
            clock.advance(Duration.ofSeconds(120));
            // Each read reloads the route from PostgreSQL, rather than retaining a planner object.
            var midway=armies.own(user).stream().filter(a->a.id.equals(slow.id)).findFirst().orElseThrow();
            assertThat(midway.cityId).isEqualTo(via);assertThat(midway.destinationCityId).isEqualTo(target);
            assertThat(midway.arrivesAt).isEqualTo(start.plusSeconds(240));
            clock.advance(Duration.ofSeconds(120));
            String destination=target;
            assertThat(armies.own(user)).allSatisfy(a->{assertThat(a.cityId).isEqualTo(destination);assertThat(a.arrivesAt).isNull();assertThat(a.marchRoute).isEmpty();});

            // Repeat from home; a captured intermediate must stop the march, not be crossed invisibly.
            for(var a:List.of(slow,fast))armies.saveArmy(a);
            assertThat(c.post("/api/armies/attack-batch",request).status()).isEqualTo(200);
            jdbc.update("UPDATE city SET country_id=NULL WHERE id=?",via);
            clock.advance(Duration.ofSeconds(300));
            String interruption=via;
            assertThat(armies.own(user)).allSatisfy(a->{assertThat(a.cityId).isEqualTo(interruption);assertThat(a.arrivesAt).isNull();});
            for(var a:List.of(slow,fast))armies.saveArmy(a);
            assertThat(c.post("/api/armies/attack-plan",request).code()).isEqualTo("NO_ROUTE");
        } finally {
            jdbc.update("UPDATE city SET country_id=? WHERE id=?",original,via);
        }
    }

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
        // multiplier %, total, regular tier, soldiers per regular slot, soldiers per command slot
        for (int[] spec : new int[][] {{100,2000,1,30,100},{150,6000,2,100,200},{300,15000,3,250,500}}) {
            JsonNode city = null;
            for (JsonNode candidate : world.get("cities")) {
                if (candidate.get("countryId").isNull() && candidate.get("multiplier").asDouble()*100==spec[0]) { city = candidate; break; }
            }
            assertThat(city).isNotNull();
            assertThat(city.get("neutralSoldiers").asInt()).isEqualTo(spec[1]);
            String path = "/api/cities/" + city.get("id").asText() + "/battlefield";
            JsonNode field = c.get(path).body();
            assertThat(field.get("size").asInt()).isEqualTo(20);
            assertThat(field.get("armies")).hasSize(11);
            int normal = 0, command = 0, soldiers = 0;
            HashSet<String> positions = new HashSet<>();
            for (JsonNode army : field.get("armies")) {
                boolean leader = army.get("classification").asText().equals("COMMAND");
                if (leader) command++; else { assertThat(army.get("classification").asText()).isEqualTo("NORMAL"); normal++; }
                positions.add(army.get("x") + ":" + army.get("y"));
                assertThat(army.get("slots")).hasSize(5);
                for (JsonNode slot : army.get("slots")) {
                    assertThat(slot.get("tier").asInt()).isEqualTo(spec[2]+(leader?1:0));
                    assertThat(slot.get("count").asInt()).isEqualTo(leader?spec[4]:spec[3]);
                    soldiers += slot.get("count").asInt();
                }
            }
            assertThat(List.of(normal, command)).containsExactly(10, 1);
            assertThat(soldiers).isEqualTo(spec[1]);
            assertThat(positions).hasSize(11);
            assertThat(c.get(path).body()).isEqualTo(field);
        }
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
        clock.advance(Duration.ofSeconds(35));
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
        assertThat(c.post("/api/armies/" + army + "/position", Map.of("x", 20, "y", 9)).code()).isEqualTo("INVALID_POSITION");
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
        army.targetX = 0;
        army.targetY = 0;
        return army;
    }
}
