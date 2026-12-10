package com.fourbanners.server;

import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.support.*;
import com.fourbanners.server.alliance.AllianceService;
import com.fourbanners.server.ai.AllianceAiService;
import com.fourbanners.server.auth.AuthService;
import com.fourbanners.server.world.*;
import static org.assertj.core.api.Assertions.*;

@org.springframework.boot.test.context.SpringBootTest(webEnvironment=org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties={"game.ai.scheduler-enabled=false","game.battle.scheduler-enabled=false"})
@org.springframework.context.annotation.Import(AllianceTest.ClockConfig.class)
class AllianceTest {
    @org.springframework.boot.test.context.TestConfiguration
    static class ClockConfig {
        @org.springframework.context.annotation.Bean @org.springframework.context.annotation.Primary
        MutableClock clock() {return new MutableClock(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS));}
    }
    @org.springframework.boot.test.web.server.LocalServerPort int port;
    @Autowired MutableClock clock;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    String uniqueName(String prefix) {return prefix+Long.toString(System.nanoTime(),36);}
    ApiClient player(String prefix) {
        var c=new ApiClient(port);c.register(uniqueName(prefix),"alliance-test-password");return c;
    }
    private static final String SCHEMA=TestDb.newSchema();
    @org.springframework.test.context.DynamicPropertySource
    static void isolated(org.springframework.test.context.DynamicPropertyRegistry registry) {
        TestDb.properties(SCHEMA).forEach((key,value)->registry.add(key,()->value));
    }
    @Autowired AllianceService alliances;
    @Autowired AllianceAiService ai;
    @Autowired AuthService auth;
    @Autowired CityArmyService armies;
    @Autowired WorldService world;
    @Autowired ObjectMapper mapper;
    ApiClient client;
    long user, group;
    String country, home, target;
    final List<Long> bots=new ArrayList<>();

    @BeforeEach void setup() throws Exception {
        client=player("alliance"); var me=client.get("/api/me").body();
        user=me.at("/player/id").asLong();country=me.at("/player/countryId").asText();home=me.at("/lands/0/cityId").asText();
        home=world.world().cities().stream().filter(c->country.equals(c.countryId())).map(WorldService.CityDto::id)
                .filter(id->world.world().routes().stream().anyMatch(r->r.from().equals(id)&&world.city(r.to()).countryId()==null || r.to().equals(id)&&world.city(r.from()).countryId()==null)).findFirst().orElseThrow();
        target=world.world().routes().stream().map(r->r.from().equals(home)?r.to():r.to().equals(home)?r.from():null)
                .filter(Objects::nonNull).filter(id->world.city(id).countryId()==null).findFirst().orElseThrow();
        var guard=BattleEngineTest.army("guard","neutral",12,1,4,4,4,4,4);guard.cityId=target;
        jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb) ON CONFLICT(city_id) DO UPDATE SET armies=EXCLUDED.armies",target,mapper.writeValueAsString(List.of(guard)));
        group=client.post("/api/alliances",Map.of("name","Cooperation test")).body().path("id").asLong();
    }
    @AfterEach void cleanup() {
        jdbc.update("DELETE FROM alliance WHERE id=?",group);
        for(long bot:bots) {
            jdbc.update("DELETE FROM army WHERE user_id=?",bot);
            jdbc.update("DELETE FROM player_state WHERE user_id=?",bot);
            jdbc.update("DELETE FROM game_user WHERE id=?",bot);
        }
        jdbc.update("DELETE FROM city_garrison WHERE city_id=?",target);
        jdbc.update("DELETE FROM army WHERE user_id=?",user);
    }
    long bot() {
        long id=auth.registerBot(uniqueName("allybot")).userId();bots.add(id);
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?",country,id);
        alliances.join(id,group);return id;
    }
    CityArmy army(long owner,String type,long count) throws Exception {
        var a=BattleEngineTest.army(UUID.randomUUID().toString(),country,10,2,count/5,count/5,count/5,count/5,count/5);
        a.ownerId=""+owner;a.leaderId=UUID.randomUUID().toString();a.cityId=home;a.type=type;a.food=count*.03;
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,owner,a.leaderId,home,mapper.writeValueAsString(a));return a;
    }
    void order(String kind,String city) {
        assertThat(client.post("/api/alliances/"+group+"/orders",Map.of("kind",kind,"cityId",city,"priority",3,"arriveAt",clock.instant().plusSeconds(300).toString())).status()).isEqualTo(200);
    }
    @Test void countsReservesAcrossLandsWithoutMultiplyingByArmies() throws Exception {
        army(user,"INFANTRY",500);army(user,"ARCHER",600);
        jdbc.update("UPDATE player_state SET state=jsonb_set(state,'{lands}',?::jsonb) WHERE user_id=?",
                "[{\"soldiers\":[{\"count\":37},{\"count\":83}]},{\"soldiers\":[{\"count\":11}]}]",user);
        var member=client.get("/api/alliances/"+group).body().at("/members/0");
        assertThat(member.path("armies").asInt()).isEqualTo(2);
        assertThat(member.path("soldiers").asLong()).isEqualTo(1100);
        assertThat(member.path("reserves").asLong()).isEqualTo(131);
    }
    @Test void adminCanInspectOtherCountriesButOrdinaryUsersCannot() throws Exception {
        long bot=bot();army(bot,"INFANTRY",500);order("ATTACK",target);ai.tick();
        assertThat(new ApiClient(port).get("/api/admin/alliances").status()).isEqualTo(401);
        assertThat(client.get("/api/admin/alliances").status()).isEqualTo(403);
        assertThat(client.get("/api/admin/alliances/"+group).status()).isEqualTo(403);
        var observer=player("adminobserver");long id=observer.get("/api/me").body().at("/player/id").asLong();
        String other=world.world().countries().stream().filter(c->!c.id().equals(country)).findFirst().orElseThrow().id();
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?",other,id);
        jdbc.update("UPDATE game_user SET is_admin=true WHERE id=?",id);
        assertThat(observer.get("/api/alliances/"+group).code()).isEqualTo("OTHER_COUNTRY");
        assertThat(observer.get("/api/admin/alliances").body().path("alliances").findValuesAsText("id")).contains(Long.toString(group));
        var result=observer.get("/api/admin/alliances/"+group);
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.body().at("/order/kind").asText()).isEqualTo("ATTACK");
        assertThat(result.body().path("responses")).hasSize(1);
        assertThat(result.body().path("assignments")).hasSize(1);
    }
    @Test void cooperativePersonalityCommitsMoreArmiesThanEconomicPersonality() throws Exception {
        long loyal=bot(),merchant=bot();
        jdbc.update("INSERT INTO ai_bot(user_id,ordinal,next_decision_at,personality) VALUES (?,1,?,'LOYALIST'),(?,2,?,'MERCHANT')",
                loyal,java.sql.Timestamp.from(clock.instant()),merchant,java.sql.Timestamp.from(clock.instant()));
        for(int i=0;i<5;i++){army(loyal,"INFANTRY",500);army(merchant,"INFANTRY",500);}
        order("ATTACK",target);ai.tick();
        var responses=alliances.detail(user,group).responses();
        assertThat(responses).anySatisfy(r->{assertThat(r.userId()).isEqualTo(loyal);assertThat(r.committed()).isEqualTo(4);});
        assertThat(responses).anySatisfy(r->{assertThat(r.userId()).isEqualTo(merchant);assertThat(r.committed()).isEqualTo(2);});
    }
    @Test void partialParticipationAndDifferentSpeedsArriveTogetherWithoutMovingHumans() throws Exception {
        long strong=bot(), weak=bot();
        var infantry=army(strong,"INFANTRY",500);var cavalry=army(strong,"CAVALRY",600);army(strong,"ARCHER",495);
        army(weak,"INFANTRY",495);var human=army(user,"INFANTRY",600);
        order("ATTACK",target);var deadline=alliances.latest(group).arriveAt();
        ai.tick();ai.tick();
        var detail=alliances.detail(user,group);
        assertThat(detail.assignments()).hasSize(2);
        assertThat(detail.responses()).anySatisfy(r->{assertThat(r.userId()).isEqualTo(strong);assertThat(r.status()).isEqualTo("PARTIAL");assertThat(r.committed()).isEqualTo(2);});
        assertThat(detail.responses()).anySatisfy(r->{assertThat(r.userId()).isEqualTo(weak);assertThat(r.status()).isEqualTo("DECLINED");});
        clock.advance(Duration.ofSeconds(180));ai.tick();
        assertThat(armies.projectedOwn(strong).stream().filter(a->a.id.equals(infantry.id)).findFirst().orElseThrow().arrivesAt).isEqualTo(deadline);
        assertThat(armies.projectedOwn(strong).stream().filter(a->a.id.equals(cavalry.id)).findFirst().orElseThrow().arrivesAt).isNull();
        clock.advance(Duration.ofSeconds(60));ai.tick();
        assertThat(armies.projectedOwn(strong).stream().filter(a->a.id.equals(cavalry.id)).findFirst().orElseThrow().arrivesAt).isEqualTo(deadline);
        clock.advance(Duration.ofSeconds(60));ai.tick();ai.tick();
        assertThat(armies.projectedOwn(strong).stream().filter(a->target.equals(a.cityId))).hasSize(2);
        assertThat(alliances.detail(user,group).assignments()).allSatisfy(a->assertThat(a.status()).isEqualTo("ARRIVED"));
        assertThat(armies.projectedOwn(user).stream().filter(a->a.id.equals(human.id)).findFirst().orElseThrow().cityId).isEqualTo(home);
        assertThat(armies.projectedOwn(user).getFirst().arrivesAt).isNull();
    }
    @Test void refuseOverwhelmingDefendersAndAssembleAtHome() throws Exception {
        long bot=bot();army(bot,"INFANTRY",500);
        var guard=BattleEngineTest.army("guard","neutral",12,4,2000,2000,2000,2000,2000);guard.cityId=target;
        jdbc.update("UPDATE city_garrison SET armies=?::jsonb WHERE city_id=?",mapper.writeValueAsString(List.of(guard)),target);
        order("ATTACK",target);ai.tick();
        assertThat(alliances.detail(user,group).responses().getFirst().status()).isEqualTo("DECLINED");
        assertThat(alliances.detail(user,group).assignments()).isEmpty();
        order("ASSEMBLE",home);ai.tick();
        assertThat(alliances.detail(user,group).assignments().getFirst().status()).isEqualTo("ARRIVED");
        assertThat(client.post("/api/alliances/"+group+"/cancel",Map.of()).status()).isEqualTo(200);
        clock.advance(Duration.ofSeconds(301));ai.tick();
        assertThat(alliances.latest(group).status()).isEqualTo("CANCELLED");
        assertThat(armies.projectedOwn(bot).getFirst().arrivesAt).isNull();
    }
    @Test void cancelledAndMissedDeparturesNeverDispatchLate() throws Exception {
        long bot=bot();army(bot,"INFANTRY",600);order("ATTACK",target);ai.tick();
        assertThat(alliances.detail(user,group).assignments().getFirst().status()).isEqualTo("PLANNED");
        alliances.cancel(user,group);clock.advance(Duration.ofSeconds(180));ai.tick();
        assertThat(armies.projectedOwn(bot).getFirst().arrivesAt).isNull();
        assertThat(alliances.detail(user,group).assignments().getFirst().status()).isEqualTo("CANCELLED");
        order("ATTACK",target);ai.tick();clock.advance(Duration.ofSeconds(185));ai.tick();
        assertThat(alliances.detail(user,group).assignments().getFirst().status()).isEqualTo("FAILED");
        assertThat(armies.projectedOwn(bot).getFirst().arrivesAt).isNull();
        order("ATTACK",target);ai.tick();
        var reduced=armies.projectedOwn(bot).getFirst();reduced.slots=CityArmy.distribute(2,499);
        jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid",mapper.writeValueAsString(reduced),reduced.id);
        ai.tick();
        assertThat(alliances.detail(user,group).assignments().getFirst().status()).isEqualTo("FAILED");
        assertThat(armies.projectedOwn(bot).getFirst().arrivesAt).isNull();
    }
    @Test void countryBoundariesLeaderPermissionsAndBotLeadership() throws Exception {
        var other=player("outsider");long outsider=other.get("/api/me").body().at("/player/id").asLong();
        String otherCountry=world.world().countries().stream().filter(c->!c.id().equals(country)).findFirst().orElseThrow().id();
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?",otherCountry,outsider);
        assertThat(other.post("/api/alliances/"+group+"/join",Map.of()).code()).isEqualTo("OTHER_COUNTRY");
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?",country,outsider);
        order("DEFEND",home);
        assertThat(other.get("/api/alliances/"+group).body().path("order").isNull()).isTrue();
        assertThat(other.post("/api/alliances/"+group+"/join",Map.of()).status()).isEqualTo(200);
        assertThat(other.post("/api/alliances/"+group+"/cancel",Map.of()).code()).isEqualTo("LEADER_ONLY");
        long leader=bot();army(leader,"INFANTRY",1000);
        alliances.cancel(user,group);alliances.transfer(user,group,leader);ai.tick();
        assertThat(alliances.latest(group).status()).isEqualTo("ACTIVE");
        assertThat(alliances.latest(group).kind()).isEqualTo("ATTACK");
        assertThat(world.city(alliances.latest(group).cityId()).countryId()).isNull();
        assertThat(client.post("/api/alliances/"+group+"/cancel",Map.of()).code()).isEqualTo("LEADER_ONLY");
    }
}
