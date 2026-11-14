package com.fourbanners.server;

import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.battle.*;
import com.fourbanners.server.support.*;
import com.fourbanners.server.world.*;
import static org.assertj.core.api.Assertions.*;

@TestPropertySource(properties={"game.battle.scheduler-enabled=false", "game.ai.scheduler-enabled=false"})
@org.springframework.boot.test.context.SpringBootTest(webEnvironment=org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.context.annotation.Import(BattleLifecycleTest.ClockConfig.class)
class BattleLifecycleTest {
    @org.springframework.boot.test.context.TestConfiguration
    static class ClockConfig {
        @org.springframework.context.annotation.Bean @org.springframework.context.annotation.Primary
        MutableClock clock() {return new MutableClock(java.time.Instant.now());}
    }
    @org.springframework.boot.test.web.server.LocalServerPort int port;
    @Autowired MutableClock clock;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    private ApiClient player(String prefix) {
        var c=new ApiClient(port); c.register(prefix+System.nanoTime()%1000000,"battle-password-for-tests");return c;
    }
    private static final String SCHEMA=TestDb.newSchema();
    @org.springframework.test.context.DynamicPropertySource
    static void isolated(org.springframework.test.context.DynamicPropertyRegistry registry) {
        TestDb.properties(SCHEMA).forEach((key,value)->registry.add(key,()->value));
    }
    @Autowired BattleService battles;
    @Autowired CityArmyService armies;
    @Autowired WorldService world;
    @Autowired ObjectMapper mapper;

    @Test void arrivalCaptureCompletionAndSimulationIsolation() throws Exception {
        var client=player("battle"); var me=client.get("/api/me").body();
        long user=me.at("/player/id").asLong(); String country=me.at("/player/countryId").asText();
        String home=me.at("/lands/0/cityId").asText();
        String city=world.world().cities().stream().filter(c->c.countryId()==null).findFirst().orElseThrow().id();
        var a=BattleEngineTest.army(UUID.randomUUID().toString(),country,9,4,1000,1000,1000,1000,1000);
        a.ownerId=""+user; a.leaderId=UUID.randomUUID().toString(); a.cityId=home;
        a.destinationCityId=city; a.targetX=9;a.targetY=10;a.departsAt=clock.instant();a.arrivesAt=clock.instant().plusSeconds(1);
        var defender=BattleEngineTest.army("guard","neutral",10,1,7,9,11,13,17);
        defender.cityId=city;
        jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb)",city,mapper.writeValueAsString(List.of(defender)));
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,user,a.leaderId,home,mapper.writeValueAsString(a));
        clock.advance(Duration.ofSeconds(1));
        try (var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var one=pool.submit(()->battles.startIfNeeded(city));
            var two=pool.submit(()->battles.startIfNeeded(city));
            one.get(); two.get();
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM battle WHERE city_id=? AND status='RUNNING'",Integer.class,city)).isEqualTo(1);
        battles.tick();
        assertThat(jdbc.queryForObject("SELECT city_id FROM army WHERE id=?::uuid",String.class,a.id)).isEqualTo(city);
        assertThat(armies.city(city).mode()).isEqualTo("BATTLE");
        assertThat(world.world().cities().stream().filter(c->c.id().equals(city)).findFirst().orElseThrow().battleActive()).isTrue();
        assertThat(client.post("/api/armies/"+a.id+"/position",Map.of("x",3,"y",3)).code()).isEqualTo("ARMY_IN_BATTLE");
        var settings=BattleEngineTest.settings(); settings.defenderCountryId="neutral";
        var simulation=client.post("/api/simulation/create",mapper.valueToTree(Map.of("armies",List.of(a,defender),"settings",settings)));
        assertThat(simulation.status()).isEqualTo(200);
        String before=jdbc.queryForObject("SELECT state::text FROM army WHERE id=?::uuid",String.class,a.id);
        assertThat(client.post("/api/simulation/step",simulation.body()).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT state::text FROM army WHERE id=?::uuid",String.class,a.id)).isEqualTo(before);
        for(int i=0;i<20 && battles.latest(city).status().equals("RUNNING");i++) {clock.advance(Duration.ofSeconds(30));battles.tick();}
        assertThat(battles.latest(city).status()).isEqualTo("DONE");
        assertThat(world.city(city).countryId()).isEqualTo(country);
        assertThat(armies.city(city).mode()).isEqualTo("PEACE");
        assertThat(client.get("/api/me").body().at("/player/kills").asLong()).isEqualTo(57);
        assertThat(armies.own(user).getFirst().slots).hasSize(5);
        long id=battles.latest(city).id(); battles.tick(); battles.startIfNeeded(city);
        assertThat(battles.latest(city).id()).isEqualTo(id);
        assertThat(client.get("/api/me").body().at("/player/kills").asLong()).isEqualTo(57);
    }

    @Test void captureRemovesLosingLandsButKeepsThePlayerAndLeader() throws Exception {
        var attacker=player("conquer");var am=attacker.get("/api/me").body();
        String country=am.at("/player/countryId").asText(); long user=am.at("/player/id").asLong();
        String other=world.world().countries().stream().filter(c->!c.id().equals(country)).findFirst().orElseThrow().id();
        var defender=new ApiClient(port);defender.session();
        assertThat(defender.post("/api/auth/register",Map.of("username","defender"+System.nanoTime()%1000000,"password","battle-password-for-tests","countryId",other)).status()).isEqualTo(200);
        var dm=defender.get("/api/me").body();String city=dm.at("/lands/0/cityId").asText();
        assertThat(defender.post("/api/leaders/recruit",Map.of("cityId",city)).status()).isEqualTo(200);
        var a=BattleEngineTest.army(UUID.randomUUID().toString(),country,9,4,1000);
        a.cityId=city;a.ownerId=""+user;a.leaderId=UUID.randomUUID().toString();
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,user,a.leaderId,city,mapper.writeValueAsString(a));
        battles.tick();
        assertThat(battles.latest(city).status()).isEqualTo("DONE");
        assertThat(world.city(city).countryId()).isEqualTo(country);
        var after=defender.get("/api/me").body();
        assertThat(after.get("lands")).isEmpty();
        assertThat(after.get("leaders")).hasSize(1);
        assertThat(after.at("/player/id")).isEqualTo(dm.at("/player/id"));
        assertThat(attacker.get("/api/me").body().get("lands")).isNotEmpty();
    }

    @Test void roundLimitReturnsSurvivingAttackersWithoutStartingAnotherBattle() throws Exception {
        var client=player("limit"); var me=client.get("/api/me").body();
        long user=me.at("/player/id").asLong(); String country=me.at("/player/countryId").asText();
        String city=world.world().cities().stream().filter(c->c.countryId()==null).reduce((a,b)->b).orElseThrow().id();
        var a=BattleEngineTest.army(UUID.randomUUID().toString(),country,9,1,10);
        a.cityId=city;a.ownerId=""+user;a.leaderId=UUID.randomUUID().toString();a.food=0;
        var d=BattleEngineTest.army("guard","neutral",10,1,10);d.cityId=city;d.food=0;
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,user,a.leaderId,city,mapper.writeValueAsString(a));
        jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb)",city,mapper.writeValueAsString(List.of(d)));
        battles.tick(); long id=battles.latest(city).id();
        for(int i=0;i<700 && battles.latest(city).status().equals("RUNNING");i++) {clock.advance(Duration.ofSeconds(30));battles.tick();}
        assertThat(battles.latest(city).state().outcome).isEqualTo(new BattleEngine.Outcome("DEFENDER","ROUND_LIMIT",100));
        assertThat(battles.latest(city).status()).isEqualTo("DONE");
        assertThat(world.city(city).countryId()).isNull();
        var returned=armies.own(user).getFirst();
        assertThat(returned.destinationCityId).isNotNull();
        assertThat(world.city(returned.destinationCityId).countryId()).isEqualTo(country);
        assertThat(returned.arrivesAt).isAfter(clock.instant());
        battles.tick(); assertThat(battles.latest(city).id()).isEqualTo(id);
    }
}
