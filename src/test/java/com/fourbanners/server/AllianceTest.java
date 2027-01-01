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
        registry.add("game.world-seed",()->"424242");
        registry.add("game.auth.registrations-per-ip",()->"100000");
        registry.add("game.auth.registrations-global",()->"100000");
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
        for(long bot:bots) jdbc.update("DELETE FROM alliance WHERE leader_id=?",bot);
        for(long bot:bots) {
            jdbc.update("DELETE FROM army WHERE user_id=?",bot);
            jdbc.update("DELETE FROM player_state WHERE user_id=?",bot);
            jdbc.update("DELETE FROM game_user WHERE id=?",bot);
        }
        jdbc.update("DELETE FROM city_garrison WHERE city_id=?",target);
        jdbc.update("DELETE FROM army WHERE user_id=?",user);
    }
    @Test void donationRequestsAreFriendlyAdvisoryAndExpireWithoutArmyAssignments() {
        var request=new AllianceService.Request("DONATE",home,clock.instant().plusSeconds(60),5,clock.instant().plusSeconds(3600));
        var order=alliances.issue(user,group,request);
        assertThat(order.kind()).isEqualTo("DONATE");
        assertThatThrownBy(()->alliances.issue(user,group,new AllianceService.Request("DONATE",target,clock.instant().plusSeconds(60),5)))
                .isInstanceOf(com.fourbanners.server.api.ApiException.class);
        ai.tick();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM alliance_assignment WHERE order_id=?",Integer.class,order.id())).isZero();
        assertThat(alliances.latest(group).status()).isEqualTo("ACTIVE");
        clock.advance(Duration.ofSeconds(3600));ai.tick();
        assertThat(alliances.latest(group).status()).isEqualTo("EXPIRED");
    }
    long bot() {
        long id=auth.registerBot(uniqueName("allybot")).userId();bots.add(id);
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?",country,id);
        alliances.join(id,group);return id;
    }
    CityArmy army(long owner,String type,long count) throws Exception {
        var a=BattleEngineTest.army(UUID.randomUUID().toString(),country,10,2,count/5,count/5,count/5,count/5,count/5);
        a.ownerId=""+owner;a.leaderId=UUID.randomUUID().toString();a.cityId=home;a.type=type;a.food=count*.15;
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,owner,a.leaderId,home,mapper.writeValueAsString(a));return a;
    }
    void order(String kind,String city) {
        assertThat(client.post("/api/alliances/"+group+"/orders",Map.of("kind",kind,"cityId",city,"priority",3,"arriveAt",clock.instant().plusSeconds(300).toString())).status()).isEqualTo(200);
    }

    void socialBot(long id,int ordinal,String personality) {
        jdbc.update("INSERT INTO ai_bot(user_id,ordinal,next_decision_at,next_alliance_at,personality) VALUES (?,?,?,?,?)",
                id,ordinal,java.sql.Timestamp.from(clock.instant()),java.sql.Timestamp.from(clock.instant()),personality);
    }

    @Test void commanderPrioritizesRichCitiesOnlyWhenItsForceCanFightThem() throws Exception {
        long leader=bot();army(leader,"INFANTRY",1000);alliances.transfer(user,group,leader);
        var rich=world.world().cities().stream().filter(c->!c.id().equals(target))
                .filter(c->world.world().routes().stream().anyMatch(r->r.from().equals(home)&&r.to().equals(c.id())||r.to().equals(home)&&r.from().equals(c.id())))
                .filter(c->jdbc.queryForObject("SELECT count(*) FROM city_garrison WHERE city_id=?",Integer.class,c.id())==0)
                .findFirst().orElseThrow();
        var oldTargetMultiplier=world.city(target).multiplier();
        try {
            jdbc.update("UPDATE city SET multiplier=1 WHERE id=?",target);
            jdbc.update("UPDATE city SET country_id=null,multiplier=3 WHERE id=?",rich.id());
            var guard=BattleEngineTest.army("rich-guard","neutral",12,1,20,20,20,20,20);guard.cityId=rich.id();
            jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb)",rich.id(),mapper.writeValueAsString(List.of(guard)));
            ai.tick();
            assertThat(alliances.latest(group).cityId()).isEqualTo(rich.id());
            alliances.cancel(leader,group);
            guard.slots=CityArmy.distribute(4,100000);
            jdbc.update("UPDATE city_garrison SET armies=?::jsonb WHERE city_id=?",mapper.writeValueAsString(List.of(guard)),rich.id());
            clock.advance(Duration.ofMinutes(30));ai.tick();
            assertThat(alliances.latest(group).cityId()).isEqualTo(target);
        } finally {
            jdbc.update("DELETE FROM city_garrison WHERE city_id=?",rich.id());
            jdbc.update("UPDATE city SET country_id=?,multiplier=? WHERE id=?",rich.countryId(),rich.multiplier(),rich.id());
            jdbc.update("UPDATE city SET multiplier=? WHERE id=?",oldTargetMultiplier,target);
        }
    }

    @Test void commanderWaitAndKeepDecisionsEachConsumeThirtyMinutes() throws Exception {
        long leader=bot();alliances.transfer(user,group,leader);
        var first=clock.instant();ai.tick();
        assertThat(alliances.latest(group)).isNull();
        army(leader,"INFANTRY",1000);
        clock.advance(Duration.ofSeconds(1799));ai.tick();
        assertThat(alliances.latest(group)).isNull();
        clock.advance(Duration.ofSeconds(1));ai.tick();
        assertThat(alliances.latest(group).status()).isEqualTo("ACTIVE");
        // A long-running ATTACK objective is retained at the next deadline, not replaced.
        alliances.issue(leader,group,new AllianceService.Request("ATTACK",target,clock.instant().plusSeconds(7200),3));
        long order=alliances.latest(group).id();
        clock.advance(Duration.ofMinutes(30));ai.tick();
        assertThat(alliances.latest(group).id()).isEqualTo(order);
        assertThat(jdbc.queryForObject("SELECT next_plan_at FROM alliance WHERE id=?",java.sql.Timestamp.class,group).toInstant()).isEqualTo(first.plusSeconds(5400));
        alliances.cancel(leader,group);
        clock.advance(Duration.ofSeconds(1799));ai.tick();
        assertThat(alliances.latest(group).status()).isEqualTo("CANCELLED");
        clock.advance(Duration.ofSeconds(1));ai.tick();
        assertThat(alliances.latest(group).status()).isEqualTo("ACTIVE");
    }

    @Test void countryGrowthAllowsAnAiMemberToFoundAnotherAllianceAtItsNextReview() {
        long leader=bot(),founder=bot();alliances.transfer(user,group,leader);
        bot();
        while(jdbc.queryForObject("SELECT count(*) FROM player_state WHERE country_id=?",Integer.class,country)<7) {
            long id=auth.registerBot(uniqueName("population")).userId();bots.add(id);
            jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?",country,id);
        }
        socialBot(founder,1,"EXPANDER");
        jdbc.update("UPDATE ai_bot SET next_alliance_at=? WHERE user_id=?",java.sql.Timestamp.from(clock.instant().plusSeconds(1800)),founder);
        ai.tick();assertThat(alliances.membership(founder)).isEqualTo(group);
        clock.advance(Duration.ofSeconds(1799));ai.tick();
        assertThat(alliances.membership(founder)).isEqualTo(group);
        clock.advance(Duration.ofSeconds(1));ai.tick();
        long formed=alliances.membership(founder);
        assertThat(formed).isNotEqualTo(group);
        assertThat(alliances.group(formed).leaderId()).isEqualTo(founder);
        assertThat(alliances.group(formed).name()).startsWith(world.world().countries().stream().filter(c->c.id().equals(country)).findFirst().orElseThrow().nameZh()+"·遠征軍團");
        assertThat(alliances.membership(user)).isEqualTo(group);
        assertThat(alliances.list(user)).hasSize(2);
        ai.tick();assertThat(alliances.list(user)).hasSize(2);
    }

    @Test void personalitiesChooseDifferentAlliancesAndDoNotLeaveHumanLeaders() {
        long establishedLeader=bot(),smallLeader=bot();
        alliances.transfer(user,group,establishedLeader);
        alliances.leave(smallLeader);long small=alliances.create(smallLeader,"小隊").id();
        for(int i=0;i<2;i++) bot();
        long builder=bot();alliances.leave(builder);
        long loyalist=bot();alliances.leave(loyalist);
        socialBot(builder,1,"BUILDER");socialBot(loyalist,2,"LOYALIST");
        // Success and membership favor the loyalist; the builder values room to grow.
        jdbc.update("UPDATE alliance SET kills=10 WHERE id=?",group);
        ai.tick();
        assertThat(alliances.membership(builder)).isEqualTo(small);
        assertThat(alliances.membership(loyalist)).isEqualTo(group);
        assertThat(alliances.group(group).members()).isLessThanOrEqualTo(alliances.group(group).capacity());
        alliances.transfer(establishedLeader,group,user);
        jdbc.update("UPDATE ai_bot SET personality='EXPANDER',next_alliance_at=? WHERE user_id=?",java.sql.Timestamp.from(clock.instant()),loyalist);
        ai.tick();assertThat(alliances.membership(loyalist)).isEqualTo(group);
        assertThat(alliances.group(group).leaderId()).isEqualTo(user);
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

    @Test void recruitmentEnforcesLevelInvitationsCapacityAndLeaderAuthority() {
        var applicant=player("candidate");var me=applicant.get("/api/me").body();long id=me.at("/player/id").asLong();
        String username=jdbc.queryForObject("SELECT username FROM game_user WHERE id=?",String.class,id);
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?",country,id);
        String path="/api/alliances/"+group;
        assertThat(applicant.post(path+"/recruitment",Map.of("minimumLevel",2,"inviteOnly",true)).code()).isEqualTo("LEADER_ONLY");
        assertThat(client.post(path+"/recruitment",Map.of("minimumLevel",2,"inviteOnly",true)).status()).isEqualTo(200);
        assertThat(client.post(path+"/invite",Map.of("username",username)).code()).isEqualTo("LEVEL_REQUIRED");
        jdbc.update("UPDATE player_state SET state=jsonb_set(state,'{kills}','5000') WHERE user_id=?",id);
        assertThat(applicant.post(path+"/join",Map.of()).code()).isEqualTo("INVITATION_REQUIRED");
        assertThat(client.post(path+"/invite",Map.of("username",username)).status()).isEqualTo(200);
        assertThat(alliances.membership(id)).isNull();
        assertThat(applicant.get("/api/alliances").body().path("invitations")).hasSize(1);
        assertThat(applicant.post(path+"/join",Map.of()).status()).isEqualTo(200);
        assertThat(applicant.post(path+"/kick",Map.of("userId",user)).code()).isEqualTo("LEADER_ONLY");
        assertThat(client.post(path+"/kick",Map.of("userId",id)).status()).isEqualTo(200);
        assertThat(alliances.membership(id)).isNull();
        alliances.recruitment(user,group,new AllianceService.Recruitment(1,false));
        assertThat(applicant.post(path+"/join",Map.of()).code()).isEqualTo("INVITATION_REQUIRED");
        assertThat(client.post(path+"/invite",Map.of("username",username)).status()).isEqualTo(200);
        for(int i=0;i<5;i++) bot();
        assertThat(alliances.group(group).level()).isEqualTo(1);
        assertThat(alliances.group(group).capacity()).isEqualTo(6);
        assertThat(applicant.post(path+"/join",Map.of()).code()).isEqualTo("ALLIANCE_FULL");
        jdbc.update("UPDATE alliance SET kills=1999 WHERE id=?",group);
        assertThat(alliances.group(group).capacity()).isEqualTo(6);
        jdbc.update("UPDATE alliance SET kills=2000 WHERE id=?",group);
        assertThat(alliances.group(group).level()).isEqualTo(2);
        assertThat(alliances.group(group).capacity()).isEqualTo(8);
        assertThat(applicant.post(path+"/join",Map.of()).status()).isEqualTo(200);
        jdbc.update("UPDATE alliance SET kills=5999 WHERE id=?",group);
        assertThat(alliances.group(group).level()).isEqualTo(2);
        jdbc.update("UPDATE alliance SET kills=6000 WHERE id=?",group);
        assertThat(alliances.group(group).level()).isEqualTo(3);
        assertThat(alliances.group(group).capacity()).isEqualTo(10);
        jdbc.update("UPDATE alliance SET kills=12000 WHERE id=?",group);
        assertThat(alliances.group(group).level()).isEqualTo(4);
        jdbc.update("UPDATE alliance SET kills=755999 WHERE id=?",group);
        assertThat(alliances.group(group).level()).isEqualTo(27);
        assertThat(alliances.group(group).capacity()).isEqualTo(58);
        jdbc.update("UPDATE alliance SET kills=756000 WHERE id=?",group);
        assertThat(alliances.group(group).level()).isEqualTo(28);
        assertThat(alliances.group(group).capacity()).isEqualTo(60);
        jdbc.update("UPDATE alliance SET kills=1000000 WHERE id=?",group);
        assertThat(alliances.group(group).level()).isEqualTo(28);
        assertThat(alliances.group(group).capacity()).isEqualTo(60);
    }

    @Test void kickedAiChoosesAnotherAllianceWithoutWaitingForItsReviewDeadline() {
        long member=bot(),otherLeader=bot();
        alliances.leave(otherLeader);
        long other=alliances.create(otherLeader,"另一軍團").id();
        socialBot(member,1,"BALANCED");
        jdbc.update("UPDATE ai_bot SET next_alliance_at=? WHERE user_id=?",java.sql.Timestamp.from(clock.instant().plusSeconds(1800)),member);
        alliances.kick(user,group,member);
        ai.tick();
        assertThat(alliances.membership(member)).isEqualTo(other);
        alliances.leave(member);
        assertThat(alliances.canJoin(member,alliances.group(group))).isFalse();
        alliances.invite(user,group,jdbc.queryForObject("SELECT username FROM game_user WHERE id=?",String.class,member));
        alliances.join(member,group);
        assertThat(alliances.membership(member)).isEqualTo(group);
    }

    @Test void concurrentOrdersHoldArmiesUntilExpiryAndCancelIndividually() throws Exception {
        long member=bot();var initial=army(member,"INFANTRY",1000);
        var first=alliances.issue(user,group,new AllianceService.Request("DEFEND",home,clock.instant().plusSeconds(60),5,clock.instant().plusSeconds(3600)));
        var second=alliances.issue(user,group,new AllianceService.Request("ASSEMBLE",home,clock.instant().plusSeconds(60),2,clock.instant().plusSeconds(7200)));
        ai.tick();
        assertThat(alliances.detail(user,group).orders()).hasSize(2);
        var orders=alliances.detail(user,group).orders();
        assertThat(orders.stream().filter(o->o.order().id()==first.id()).findFirst().orElseThrow().assignments()).hasSize(1);
        assertThat(orders.stream().filter(o->o.order().id()==second.id()).findFirst().orElseThrow().assignments()).isEmpty();
        clock.advance(Duration.ofSeconds(1800));ai.tick();
        assertThat(alliances.detail(user,group).orders()).hasSize(2);
        army(member,"CAVALRY",600);clock.advance(Duration.ofSeconds(30));ai.tick();
        assertThat(alliances.detail(user,group).orders().stream().flatMap(o->o.assignments().stream()).map(AllianceService.Assignment::armyId).distinct()).hasSize(2);
        jdbc.update("DELETE FROM army WHERE id=?::uuid",initial.id);
        army(member,"ARCHER",700);clock.advance(Duration.ofSeconds(30));ai.tick();
        assertThat(alliances.detail(user,group).orders().stream().flatMap(o->o.assignments().stream()).filter(a->a.status().equals("ARRIVED"))).hasSize(2);
        assertThat(client.post("/api/alliances/"+group+"/orders/"+second.id()+"/cancel",Map.of()).status()).isEqualTo(200);
        assertThat(alliances.detail(user,group).orders()).hasSize(1);
        alliances.kick(user,group,member);
        assertThat(alliances.detail(user,group).orders().getFirst().assignments()).noneMatch(a->a.status().equals("ARRIVED"));
        assertThat(armies.projectedOwn(member)).hasSize(2);
        clock.advance(Duration.ofSeconds(1740));ai.tick();
        assertThat(alliances.detail(user,group).orders()).isEmpty();
    }

    @Test void aiLeaderPolicyDependsOnPersonalityAndPreservesExistingMembers() {
        long leader=bot();alliances.transfer(user,group,leader);socialBot(leader,1,"TACTICIAN");
        long candidate=bot();
        alliances.leave(candidate);
        jdbc.update("UPDATE player_state SET state=jsonb_set(state,'{kills}','15000') WHERE user_id IN (?,?)",leader,candidate);
        ai.tick();
        assertThat(alliances.group(group).minimumLevel()).isEqualTo(3);
        assertThat(alliances.group(group).inviteOnly()).isTrue();
        assertThat(alliances.membership(user)).isEqualTo(group);
        jdbc.update("UPDATE ai_bot SET personality='LOYALIST' WHERE user_id=?",leader);
        clock.advance(Duration.ofMinutes(30));ai.tick();
        assertThat(alliances.group(group).minimumLevel()).isEqualTo(1);
        assertThat(alliances.group(group).inviteOnly()).isFalse();
    }
    @Test void enemyCityEndpointRedactsStrengthButFriendlyAndNeutralRemainVisible() throws Exception {
        army(user,"INFANTRY",725);
        var observer=player("scout");long observerId=observer.get("/api/me").body().at("/player/id").asLong();
        String other=world.world().countries().stream().filter(c->!c.id().equals(country)).findFirst().orElseThrow().id();
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?",other,observerId);
        String path="/api/cities/"+home+"/battlefield";
        var hidden=observer.get(path).body().at("/armies/0");
        assertThat(hidden.path("strengthHidden").asBoolean()).isTrue();
        assertThat(hidden.path("slots")).isEmpty();
        assertThat(hidden.path("food").asDouble()).isZero();
        assertThat(client.get(path).body().at("/armies/0/slots/0/count").asInt()).isEqualTo(145);
        assertThat(observer.get("/api/cities/"+target+"/battlefield").body().at("/armies/0/slots/0/count").asInt()).isEqualTo(4);
        assertThat(armies.projectedOwn(user).getFirst().slots.getFirst().count()).isEqualTo(145);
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
        long higherGroup=observer.post("/api/alliances",Map.of("name","Higher level alliance")).body().path("id").asLong();
        try {
            jdbc.update("UPDATE alliance SET kills=10000 WHERE id=?",higherGroup);
            var adminList=observer.get("/api/admin/alliances").body();
            var ids=adminList.path("alliances").findValuesAsText("id");
            assertThat(ids).contains(Long.toString(higherGroup),Long.toString(group));
            assertThat(ids.indexOf(Long.toString(higherGroup))).isLessThan(ids.indexOf(Long.toString(group)));
            assertThat(adminList.path("activities")).anySatisfy(act->{
                assertThat(act.path("allianceId").asLong()).isEqualTo(group);
                assertThat(act.path("countryId").asText()).isEqualTo(country);
                assertThat(act.at("/order/kind").asText()).isEqualTo("ATTACK");
                assertThat(act.path("responses")).hasSize(1);
                assertThat(act.path("assignments")).hasSize(1);
            });
        } finally {
            jdbc.update("DELETE FROM alliance WHERE id=?",higherGroup);
        }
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
        assertThat(responses).anySatisfy(r->{assertThat(r.userId()).isEqualTo(loyal);assertThat(r.committed()).isEqualTo(5);});
        assertThat(responses).anySatisfy(r->{assertThat(r.userId()).isEqualTo(merchant);assertThat(r.committed()).isEqualTo(3);});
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
    @Test void largeBattleRequiresFifteenRoundsOfFoodBeforeCommitting() throws Exception {
        long member=bot();var force=army(member,"INFANTRY",1000);
        force.food=120; // 12 rounds: enough for normal battles (10), below large-battle threshold (15)
        jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid",mapper.writeValueAsString(force),force.id);
        var guards=new ArrayList<CityArmy>();
        for(int i=0;i<39;i++) {
            var guard=BattleEngineTest.army("large-"+i,"neutral",12,1,1);guard.cityId=target;guards.add(guard);
        }
        jdbc.update("UPDATE city_garrison SET armies=?::jsonb WHERE city_id=?",mapper.writeValueAsString(guards),target);
        order("ATTACK",target);ai.tick();
        assertThat(alliances.detail(user,group).assignments()).isEmpty();
        force.food=150;
        jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid",mapper.writeValueAsString(force),force.id);
        clock.advance(Duration.ofSeconds(30));ai.tick();
        assertThat(alliances.detail(user,group).assignments()).hasSize(1);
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
        assertThat(world.city(alliances.latest(group).cityId()).countryId()).isNotEqualTo(country);
        assertThat(client.post("/api/alliances/"+group+"/cancel",Map.of()).code()).isEqualTo("LEADER_ONLY");
    }

    @Test void largeAllianceWithFifteenRoundArmiesAttacksTriangleCityAtHighPriority() throws Exception {
        long leader = bot();
        for (int i = 0; i < 30; i++) army(leader, "INFANTRY", 600); // 15 rounds of food each; 30 + 11 defenders = 41 >= 40
        alliances.transfer(user, group, leader);
        double oldMult = world.city(target).multiplier();
        var guards = new ArrayList<CityArmy>();
        for (int i = 0; i < 11; i++) {
            var g = BattleEngineTest.army("tri-guard-" + i, "neutral", 12, 2, 100, 100, 100, 100, 100);
            g.cityId = target;
            guards.add(g);
        }
        try {
            jdbc.update("UPDATE city SET country_id=null, multiplier=1.5 WHERE id=?", target);
            jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb) ON CONFLICT(city_id) DO UPDATE SET armies=EXCLUDED.armies",
                    target, mapper.writeValueAsString(guards));
            ai.tick();
            var latest = alliances.latest(group);
            assertThat(latest).isNotNull();
            assertThat(latest.status()).isEqualTo("ACTIVE");
            assertThat(latest.kind()).isEqualTo("ATTACK");
            assertThat(latest.priority()).isEqualTo(5);
            assertThat(alliances.detail(user, group).assignments()).isNotEmpty();
        } finally {
            jdbc.update("UPDATE city SET multiplier=? WHERE id=?", oldMult, target);
        }
    }

    @Test void largeAllianceAssessesHundredsOfArmiesQuicklyWithoutTimingOut() throws Exception {
        jdbc.update("UPDATE alliance SET kills=800000 WHERE id=?", group);
        for (int i = 0; i < 20; i++) {
            long b = bot();
            for (int j = 0; j < 20; j++) army(b, "INFANTRY", 600);
        }
        order("ATTACK", target);
        long start = System.nanoTime();
        ai.tick();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        var detail = alliances.detail(user, group);
        assertThat(detail.responses()).hasSize(20);
        assertThat(detail.assignments()).isNotEmpty();
        assertThat(elapsedMs).isLessThan(3000L);
    }

    @Test void armiesInActiveBattleCityAreSkippedDuringAssessment() throws Exception {
        long member = bot();
        army(member, "INFANTRY", 1000);
        jdbc.update("INSERT INTO battle(city_id,status,checkpoint,next_action_at) VALUES (?,'RUNNING','{}'::jsonb,?)",
                home, java.sql.Timestamp.from(clock.instant().plusSeconds(3600)));
        try {
            assertThat(world.city(home).battleActive()).isTrue();
            order("ATTACK", target);
            ai.tick();
            var detail = alliances.detail(user, group);
            assertThat(detail.responses()).hasSize(1);
            assertThat(detail.responses().getFirst().status()).isEqualTo("DECLINED");
            assertThat(detail.assignments()).isEmpty();
        } finally {
            jdbc.update("DELETE FROM battle WHERE city_id=?", home);
        }
    }

    @Test void allianceAttacksWarEnemyCountryWithLowerBar() throws Exception {
        long leader = bot();
        alliances.transfer(user, group, leader);
        String enemyCountry = world.world().countries().stream().map(WorldService.CountryDto::id)
                .filter(id -> !id.equals(country)).findFirst().orElseThrow();
        long enemyOwner = auth.registerBot(uniqueName("warbot")).userId();
        bots.add(enemyOwner);
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?", enemyCountry, enemyOwner);
        jdbc.update("UPDATE city SET country_id=? WHERE id=?", enemyCountry, target);
        jdbc.update("DELETE FROM city_garrison WHERE city_id=?", target);
        String a = country.compareTo(enemyCountry) < 0 ? country : enemyCountry;
        String b = country.compareTo(enemyCountry) < 0 ? enemyCountry : country;
        jdbc.update("INSERT INTO country_relation(country_a,country_b,score) VALUES (?,?,?) "
                + "ON CONFLICT(country_a,country_b) DO UPDATE SET score=EXCLUDED.score", a, b, -80);
        // Place one enemy army at target and one slightly stronger bot army at home (meets WAR 1.05x, below FRIENDLY 1.65x).
        var enemyArmy = BattleEngineTest.army("war-def-1", enemyCountry, 10, 2, 180, 180, 180, 180, 180);
        enemyArmy.cityId = target;
        enemyArmy.ownerId = "" + enemyOwner;
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,'enemy-ldr',?,?::jsonb)",
                UUID.randomUUID().toString(), enemyOwner, target, mapper.writeValueAsString(enemyArmy));
        army(leader, "INFANTRY", 1000);
        ai.tick();
        var latest = alliances.latest(group);
        assertThat(latest).isNotNull();
        assertThat(latest.kind()).isEqualTo("ATTACK");
        assertThat(latest.cityId()).isEqualTo(target);
        assertThat(latest.priority()).isEqualTo(4);
    }

    @Test void reactiveDefenseIssuesConcurrentOrderWhileAttackActive() throws Exception {
        long leader = bot();
        alliances.transfer(user, group, leader);
        army(leader, "INFANTRY", 1000);
        // Pick a second friendly city connected to home so the army at home is not trapped in combat.
        String threatenedCity = world.world().routes().stream()
                .map(r -> r.from().equals(home) ? r.to() : r.to().equals(home) ? r.from() : null)
                .filter(id -> id != null && !id.equals(target) && country.equals(world.city(id).countryId()))
                .findFirst().orElseThrow();
        // Issue an active ATTACK order first.
        alliances.issue(leader, group, new AllianceService.Request("ATTACK", target, clock.instant().plusSeconds(3600), 3));
        long attackOrderId = alliances.latest(group).id();
        // First tick commits the initial attacker; then a second idle army arrives as a reserve.
        ai.tick();
        long defender = bot();
        army(defender, "INFANTRY", 1000);
        // Now threaten the adjacent friendly city with an active battle.
        jdbc.update("INSERT INTO battle(city_id,status,checkpoint,next_action_at) VALUES (?,'RUNNING','{}'::jsonb,?)",
                threatenedCity, java.sql.Timestamp.from(clock.instant().plusSeconds(3600)));
        try {
            clock.advance(Duration.ofSeconds(31));
            ai.tick();
            var active = alliances.orders(group).stream().filter(o -> o.status().equals("ACTIVE")).toList();
            assertThat(active).anySatisfy(o -> assertThat(o.id()).isEqualTo(attackOrderId));
            assertThat(active).anySatisfy(o -> {
                assertThat(o.kind()).isIn("DEFEND", "ASSEMBLE");
                assertThat(o.priority()).isEqualTo(5);
            });
        } finally {
            jdbc.update("DELETE FROM battle WHERE city_id=?", threatenedCity);
        }
    }

    @Test void nearbyHumanArmyCountsTowardAttackThresholdWithoutMoving() throws Exception {
        long member = bot();
        // Bot alone has 600 soldiers vs 1000 neutral defenders; adjacent human army has 1000 soldiers.
        army(member, "INFANTRY", 600);
        var humanArmy = army(user, "INFANTRY", 1000);
        jdbc.update("UPDATE city SET country_id=null WHERE id=?", target);
        var guard = BattleEngineTest.army("near-guard-1", "neutral", 10, 2, 200, 200, 200, 200, 200);
        guard.cityId = target;
        jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb) "
                + "ON CONFLICT(city_id) DO UPDATE SET armies=EXCLUDED.armies", target, mapper.writeValueAsString(List.of(guard)));
        order("ATTACK", target);
        ai.tick();
        var detail = alliances.detail(user, group);
        assertThat(detail.assignments()).anySatisfy(a -> assertThat(a.userId()).isEqualTo(member));
        assertThat(detail.assignments()).noneSatisfy(a -> assertThat(a.armyId()).isEqualTo(humanArmy.id));
    }

    @Test void assembleBranchTriggeredWhenDirectDefendOverwhelmed() throws Exception {
        long leader = bot();
        alliances.transfer(user, group, leader);
        // Small defending army (600) vs overwhelming incoming enemy army (5000).
        army(leader, "INFANTRY", 600);
        String enemyCountry = world.world().countries().stream().map(WorldService.CountryDto::id)
                .filter(id -> !id.equals(country)).findFirst().orElseThrow();
        long enemyOwner = auth.registerBot(uniqueName("ovwbot")).userId();
        bots.add(enemyOwner);
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?", enemyCountry, enemyOwner);
        String threatenedCity = world.world().routes().stream()
                .map(r -> r.from().equals(home) ? r.to() : r.to().equals(home) ? r.from() : null)
                .filter(id -> id != null && !id.equals(target) && country.equals(world.city(id).countryId()))
                .findFirst().orElseThrow();
        jdbc.update("UPDATE city SET multiplier=1.0 WHERE id=?", threatenedCity);
        var huge = BattleEngineTest.army("ovw-1", enemyCountry, 10, 3, 1000, 1000, 1000, 1000, 1000);
        huge.cityId = target;
        huge.destinationCityId = threatenedCity;
        huge.arrivesAt = clock.instant().plusSeconds(60);
        huge.ownerId = "" + enemyOwner;
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,'ovw-ldr',?,?::jsonb)",
                UUID.randomUUID().toString(), enemyOwner, target, mapper.writeValueAsString(huge));
        clock.advance(Duration.ofSeconds(31));
        ai.tick();
        var active = alliances.orders(group).stream().filter(o -> o.status().equals("ACTIVE")).toList();
        assertThat(active).anySatisfy(o -> {
            assertThat(o.kind()).isEqualTo("ASSEMBLE");
            assertThat(o.priority()).isEqualTo(5);
        });
    }

    @Test void retakeAttackIssuedAfterAssembledCityFallsEvenDuringAnotherAttack() throws Exception {
        long leader = bot();
        alliances.transfer(user, group, leader);
        // Existing active ATTACK order on another city.
        alliances.issue(leader, group, new AllianceService.Request("ATTACK", target, clock.instant().plusSeconds(3600), 3));
        // Find a city adjacent to home that has just fallen to an enemy country.
        String fallenCity = world.world().routes().stream()
                .map(r -> r.from().equals(home) ? r.to() : r.to().equals(home) ? r.from() : null)
                .filter(id -> id != null && !id.equals(target))
                .findFirst().orElseThrow();
        String enemyCountry = world.world().countries().stream().map(WorldService.CountryDto::id)
                .filter(id -> !id.equals(country)).findFirst().orElseThrow();
        long enemyOwner = auth.registerBot(uniqueName("retbot")).userId();
        bots.add(enemyOwner);
        jdbc.update("UPDATE player_state SET country_id=? WHERE user_id=?", enemyCountry, enemyOwner);
        jdbc.update("UPDATE city SET country_id=? WHERE id=?", enemyCountry, fallenCity);
        jdbc.update("DELETE FROM city_garrison WHERE city_id=?", fallenCity);
        var weakDef = BattleEngineTest.army("ret-def-1", enemyCountry, 10, 2, 100, 100, 100, 100, 100);
        weakDef.cityId = fallenCity;
        weakDef.ownerId = "" + enemyOwner;
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,'ret-ldr',?,?::jsonb)",
                UUID.randomUUID().toString(), enemyOwner, fallenCity, mapper.writeValueAsString(weakDef));
        // Staged force at home + recorded ASSEMBLE retake watch.
        army(leader, "INFANTRY", 1000);
        ai.recordRetakeWatch(group, home, fallenCity);
        clock.advance(Duration.ofSeconds(31));
        ai.tick();
        var active = alliances.orders(group).stream().filter(o -> o.status().equals("ACTIVE")).toList();
        assertThat(active).anySatisfy(o -> {
            assertThat(o.kind()).isEqualTo("ATTACK");
            assertThat(o.cityId()).isEqualTo(target);
        });
        assertThat(active).anySatisfy(o -> {
            assertThat(o.kind()).isEqualTo("ATTACK");
            assertThat(o.cityId()).isEqualTo(fallenCity);
            assertThat(o.priority()).isEqualTo(4);
        });
    }

    @Test void longSiegeExtendsActiveDefendOrderInsteadOfExpiring() throws Exception {
        long leader = bot();
        alliances.transfer(user, group, leader);
        java.time.Instant initialExpiry = clock.instant().plusSeconds(30);
        alliances.issue(leader, group, new AllianceService.Request("DEFEND", home, clock.instant().plusSeconds(15), 5, initialExpiry));
        long orderId = alliances.latest(group).id();
        jdbc.update("INSERT INTO battle(city_id,status,checkpoint,next_action_at) VALUES (?,'RUNNING','{}'::jsonb,?)",
                home, java.sql.Timestamp.from(clock.instant().plusSeconds(3600)));
        try {
            clock.advance(Duration.ofSeconds(5));
            ai.tick();
            var active = alliances.orders(group).stream().filter(o -> o.id() == orderId).findFirst().orElseThrow();
            assertThat(active.status()).isEqualTo("ACTIVE");
            assertThat(active.expiresAt()).isAfter(initialExpiry);
        } finally {
            jdbc.update("DELETE FROM battle WHERE city_id=?", home);
        }
    }

    @Test void defenseOrderCapAndDeduplication() throws Exception {
        long leader = bot();
        alliances.transfer(user, group, leader);
        army(leader, "INFANTRY", 1000);
        // Find 3 distinct friendly cities to threaten at once.
        List<String> friendlyCities = world.world().cities().stream()
                .filter(c -> country.equals(c.countryId()) && !c.id().equals(target))
                .map(WorldService.CityDto::id).limit(3).toList();
        assertThat(friendlyCities).hasSize(3);
        // Already at cap (2 active DEFEND orders).
        alliances.issue(leader, group, new AllianceService.Request("DEFEND", friendlyCities.get(0), clock.instant().plusSeconds(3600), 5));
        alliances.issue(leader, group, new AllianceService.Request("DEFEND", friendlyCities.get(1), clock.instant().plusSeconds(3600), 5));
        jdbc.update("INSERT INTO battle(city_id,status,checkpoint,next_action_at) VALUES (?,'RUNNING','{}'::jsonb,?)",
                friendlyCities.get(2), java.sql.Timestamp.from(clock.instant().plusSeconds(3600)));
        try {
            clock.advance(Duration.ofSeconds(31));
            ai.tick();
            long defenseCount = alliances.orders(group).stream()
                    .filter(o -> o.status().equals("ACTIVE") && (o.kind().equals("DEFEND") || o.kind().equals("ASSEMBLE")))
                    .count();
            assertThat(defenseCount).isEqualTo(2);
        } finally {
            jdbc.update("DELETE FROM battle WHERE city_id=?", friendlyCities.get(2));
        }
    }
}
