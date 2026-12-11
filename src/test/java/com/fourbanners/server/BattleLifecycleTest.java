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

@TestPropertySource(properties={"game.battle.scheduler-enabled=false", "game.ai.scheduler-enabled=false",
        "game.auth.registrations-per-ip=1000","game.auth.registrations-global=1000"})
@org.springframework.boot.test.context.SpringBootTest(webEnvironment=org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT)
@org.springframework.context.annotation.Import(BattleLifecycleTest.ClockConfig.class)
class BattleLifecycleTest {
    @org.springframework.boot.test.context.TestConfiguration
    static class ClockConfig {
        @org.springframework.context.annotation.Bean @org.springframework.context.annotation.Primary
        MutableClock clock() {return new MutableClock(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));}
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
    @Autowired com.fourbanners.server.economy.PlayerStateStore players;

    @Test void failedSettlementRollsBackOnlyItsBattleAndRetryCreditsExactlyOnce() throws Exception {
        List<ApiClient> clients=List.of(player("retry"),player("independent"));
        var cities=world.world().cities().stream().filter(c->c.countryId()==null&&!c.battleActive()).limit(2).toList();
        List<Long> users=new ArrayList<>();
        for(int i=0;i<2;i++) {
            var me=clients.get(i).get("/api/me").body();long user=me.at("/player/id").asLong();users.add(user);
            String city=cities.get(i).id();
            var a=BattleEngineTest.army(UUID.randomUUID().toString(),me.at("/player/countryId").asText(),9,4,1000);
            a.cityId=city;a.ownerId=""+user;a.leaderId=UUID.randomUUID().toString();
            var d=BattleEngineTest.army("guard","neutral",10,1,7);d.cityId=city;d.speed=1;
            jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,user,a.leaderId,city,mapper.writeValueAsString(a));
            jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb) ON CONFLICT(city_id) DO UPDATE SET armies=excluded.armies",city,mapper.writeValueAsString(List.of(d)));
        }
        jdbc.execute("ALTER TABLE battle_report ADD CONSTRAINT injected_report_failure CHECK(user_id<>"+users.getFirst()+") NOT VALID");
        try {
            for(int i=0;i<15;i++){battles.tick();clock.advance(Duration.ofSeconds(30));}
            assertThat(battles.latest(cities.getFirst().id()).status()).isEqualTo("RUNNING");
            assertThat(world.city(cities.getFirst().id()).countryId()).isNull();
            assertThat(players.load(users.getFirst()).kills).isZero();
            assertThat(clients.getFirst().get("/api/reports").body()).isEmpty();
            assertThat(battles.latest(cities.getLast().id()).status()).isEqualTo("DONE");
            assertThat(players.load(users.getLast()).kills).isEqualTo(7);
            assertThat(clients.getLast().get("/api/reports").body()).hasSize(1);
        } finally {jdbc.execute("ALTER TABLE battle_report DROP CONSTRAINT injected_report_failure");}
        battles.tick();battles.tick();
        assertThat(battles.latest(cities.getFirst().id()).status()).isEqualTo("DONE");
        assertThat(players.load(users.getFirst()).kills).isEqualTo(7);
        assertThat(clients.getFirst().get("/api/reports").body()).hasSize(1);
    }

    @Test void arrivalCaptureCompletionAndSimulationIsolation() throws Exception {
        var client=player("battle"); var me=client.get("/api/me").body();
        long user=me.at("/player/id").asLong(); String country=me.at("/player/countryId").asText();
        String home=me.at("/lands/0/cityId").asText();
        assertThat(client.post("/api/leaders/recruit",Map.of("cityId",home)).status()).isEqualTo(200);
        var playerState=players.load(user);var leader=playerState.leaders.getFirst();
        playerState.kills=4990;leader.kills=90;leader.attack=1000;leader.speed=1000;leader.leadership=1000;
        leader.attackGrowth=.6;leader.speedGrowth=1.2;leader.leadershipGrowth=2.5;players.save(user,playerState);
        String city=world.world().cities().stream().filter(c->c.countryId()==null).findFirst().orElseThrow().id();
        var a=BattleEngineTest.army(UUID.randomUUID().toString(),country,9,4,1000,1000,1000,1000,1000);
        a.ownerId=""+user; a.leaderId=leader.id; a.cityId=home;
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
        var publicBattle=client.get("/api/cities/"+city+"/battle").body().path("battle");
        assertThat(publicBattle.path("roster").findValuesAsText("ownerName")).contains(me.at("/player/username").asText());
        assertThat(world.world().cities().stream().filter(c->c.id().equals(city)).findFirst().orElseThrow().battleActive()).isTrue();
        assertThat(client.post("/api/armies/"+a.id+"/position",Map.of("x",3,"y",3)).code()).isEqualTo("ARMY_IN_BATTLE");
        var settings=BattleEngineTest.settings(); settings.defenderCountryId="neutral";
        var simulation=client.post("/api/simulation/create",mapper.valueToTree(Map.of("armies",List.of(a,defender),"settings",settings)));
        assertThat(simulation.status()).isEqualTo(200);
        String before=jdbc.queryForObject("SELECT state::text FROM army WHERE id=?::uuid",String.class,a.id);
        assertThat(client.post("/api/simulation/step",simulation.body()).status()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT state::text FROM army WHERE id=?::uuid",String.class,a.id)).isEqualTo(before);
        var displayedSlots=new java.util.ArrayList<Integer>();
        for(int i=0;i<20 && battles.latest(city).status().equals("RUNNING");i++) {
            clock.advance(Duration.ofSeconds(30));battles.tick();
            var snapshot=battles.latest(city);
            if ("ATTACK".equals(snapshot.event().get("kind"))) {
                displayedSlots.add(((Number)snapshot.event().get("slotIndex")).intValue());
                assertThat(snapshot.durationMs()).isEqualTo(2000);
            }
        }
        assertThat(displayedSlots).containsExactly(0,1,2,3,4);
        assertThat(battles.latest(city).status()).isEqualTo("DONE");
        assertThat(world.city(city).countryId()).isEqualTo(country);
        assertThat(armies.city(city).mode()).isEqualTo("PEACE");
        var after=client.get("/api/me").body();
        assertThat(after.at("/player/kills").asLong()).isEqualTo(5047);
        assertThat(after.at("/player/level").asInt()).isEqualTo(2);
        assertThat(after.at("/player/nextLevelKills").asLong()).isEqualTo(7500);
        assertThat(after.at("/player/dailyMoney").asLong()).isEqualTo(600);
        assertThat(after.at("/leaders/0/kills").asLong()).isEqualTo(147);
        assertThat(after.at("/leaders/0/level").asInt()).isEqualTo(2);
        assertThat(after.at("/leaders/0/attack").asInt()).isEqualTo(1000);
        assertThat(after.at("/leaders/0/speed").asInt()).isEqualTo(1001);
        assertThat(after.at("/leaders/0/leadership").asInt()).isEqualTo(1002);
        assertThat(armies.own(user).getFirst().slots).hasSize(5);
        long id=battles.latest(city).id(); battles.tick(); battles.startIfNeeded(city);
        assertThat(battles.latest(city).id()).isEqualTo(id);
        assertThat(client.get("/api/me").body().at("/player/kills").asLong()).isEqualTo(5047);
        var reports=client.get("/api/reports").body();assertThat(reports).hasSize(1);
        assertThat(reports.at("/0/kills").asLong()).isEqualTo(57);
        assertThat(reports.at("/0/armies/0/foodUsed").asDouble()).isGreaterThan(0);
        assertThat(reports.at("/0/levelBefore").asInt()).isEqualTo(2);
        assertThat(reports.at("/0/levelAfter").asInt()).isEqualTo(2);
        assertThat(client.post("/api/reports/"+id+"/read",Map.of()).status()).isEqualTo(200);
        assertThat(client.get("/api/reports").body().at("/0/read").asBoolean()).isTrue();
        var stranger=player("observer");assertThat(stranger.get("/api/reports").body()).isEmpty();
        assertThat(stranger.post("/api/reports/"+id+"/read",Map.of()).status()).isEqualTo(404);
    }

    @Test void tenPlayersJoinOneBattleThroughTimedMarches() throws Exception {
        var first=player("wave");var me=first.get("/api/me").body();
        String country=me.at("/player/countryId").asText();
        var route=world.world().routes().stream().filter(r->country.equals(world.city(r.from()).countryId()) && world.city(r.to()).countryId()==null).findFirst().orElseThrow();
        String city=route.to();
        var guard=BattleEngineTest.army("guard","neutral",10,1,1000);guard.cityId=city;guard.food=0;
        jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb)",city,mapper.writeValueAsString(List.of(guard)));
        List<String> ids=new ArrayList<>();
        for(int i=0;i<10;i++) {
            var p=i==0?first:new ApiClient(port);
            if(i>0){p.session();assertThat(p.post("/api/auth/register",Map.of("username","wave"+i+System.nanoTime()%1000000,"password","battle-password-for-tests","countryId",country)).status()).isEqualTo(200);}
            long user=p.get("/api/me").body().at("/player/id").asLong();
            var a=BattleEngineTest.army(UUID.randomUUID().toString(),country,9,1,100);a.cityId=route.from();a.ownerId=""+user;a.leaderId=UUID.randomUUID().toString();a.food=0;ids.add(a.id);
            jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,user,a.leaderId,a.cityId,mapper.writeValueAsString(a));
            assertThat(p.post("/api/armies/"+a.id+"/attack",Map.of("cityId",city)).status()).isEqualTo(200);
            clock.advance(Duration.ofSeconds(i==0?121:1));battles.tick();
        }
        long id=battles.latest(city).id();
        clock.advance(Duration.ofSeconds(130));
        for(int i=0;i<40;i++){battles.tick();clock.advance(Duration.ofSeconds(15));}
        assertThat(battles.latest(city).id()).isEqualTo(id);
        assertThat(battles.latest(city).roster()).extracting(a->a.id).containsAll(ids);
        assertThat(battles.latest(city).state().armies).extracting(a->a.id).containsAll(ids);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM battle WHERE city_id=?",Integer.class,city)).isEqualTo(1);
        var current=first.get("/api/cities/"+city+"/battle").body();
        var spectator=player("spectator");
        assertThat(spectator.get("/api/cities/"+city+"/battle").body()).isEqualTo(current);
        assertThat(current.at("/battle/state/round").asInt()).isGreaterThan(1);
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
        var report=client.get("/api/reports").body();
        assertThat(report).hasSize(1);
        assertThat(report.at("/0/won").asBoolean()).isFalse();
        assertThat(report.at("/0/kills").asLong()).isZero();
        assertThat(report.at("/0/armies/0/survivors").asLong()).isEqualTo(10);
    }
}
