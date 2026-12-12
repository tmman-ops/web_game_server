package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.ai.AiPilotService;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.auth.AuthService;
import com.fourbanners.server.economy.EconomyService;
import com.fourbanners.server.support.IntegrationTestBase;
import com.fourbanners.server.world.WorldService;

class AiPilotTest extends IntegrationTestBase {

    @Autowired AiPilotService pilot;
    @Autowired ObjectMapper mapper;
    @Autowired EconomyService economy;
    @Autowired AuthService auth;
    @Autowired WorldService world;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("battleClock") org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler battleClock;
    @Autowired @org.springframework.beans.factory.annotation.Qualifier("aiClock") org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler aiClock;
    @Autowired org.springframework.transaction.support.TransactionTemplate transaction;

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"VANGUARD,INFANTRY,500", "RIDER,CAVALRY,400", "ARCHER,ARCHER,350"})
    void specialistsBuildTechnologyAndTrainLargerPreferredArmies(String personality,String unit,int batch) throws Exception {
        long bot=militaryBot(personality,unit,1,false);
        pilot.runDue(true);
        var state=economy.project(bot);
        assertThat(state.jobs()).anySatisfy(j->{assertThat(j.kind()).isEqualTo("BUILD");assertThat(j.type()).isEqualTo("TECHNOLOGY");});
        assertThat(state.jobs()).anySatisfy(j->{assertThat(j.kind()).isEqualTo("TRAIN");assertThat(j.type()).isEqualTo(unit);assertThat(j.tier()).isEqualTo(1);assertThat(j.count()).isEqualTo(batch);});
        assertThat(state.jobs()).noneMatch(j->j.kind().equals("INVENT"));
    }

    @Test void inventionIsQueuedOnceAndOnlyCompletedResearchEnablesHigherTierTraining() throws Exception {
        long bot=militaryBot("RIDER","CAVALRY",1,true);
        pilot.runDue(true);
        var initial=economy.project(bot);
        assertThat(initial.jobs()).anySatisfy(j->{assertThat(j.kind()).isEqualTo("INVENT");assertThat(j.type()).isEqualTo("CAVALRY");assertThat(j.tier()).isEqualTo(2);});
        assertThat(initial.jobs()).filteredOn(j->j.kind().equals("TRAIN")).allMatch(j->j.tier()==1);
        clock.advance(Duration.ofSeconds(1));
        jdbc.update("UPDATE ai_bot SET next_decision_at=?",Timestamp.from(clock.instant()));
        pilot.runDue(true);
        assertThat(economy.project(bot).jobs()).filteredOn(j->j.kind().equals("INVENT")).hasSize(1);
        clock.advance(Duration.ofMinutes(30));
        jdbc.update("UPDATE ai_bot SET next_land_index=0,next_decision_at=?",Timestamp.from(clock.instant()));
        pilot.runDue(true);
        var later=economy.project(bot);
        assertThat(later.lands().getFirst().invented()).contains("CAVALRY:2");
        assertThat(later.jobs()).anySatisfy(j->{assertThat(j.kind()).isEqualTo("TRAIN");assertThat(j.type()).isEqualTo("CAVALRY");assertThat(j.tier()).isEqualTo(2);});
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"9,2", "10,3"})
    void eliteTrainingRequiresCompletedMaximumBarracks(int level,int expectedTier) throws Exception {
        long bot=militaryBot("VANGUARD","INFANTRY",level,true);
        jdbc.update("UPDATE player_state SET state=jsonb_set(state,'{lands,0,invented}','[\"INFANTRY:2\",\"INFANTRY:3\"]') WHERE user_id=?",bot);
        pilot.runDue(true);
        assertThat(economy.project(bot).jobs()).anySatisfy(j->{assertThat(j.kind()).isEqualTo("TRAIN");assertThat(j.tier()).isEqualTo(expectedTier);});
        if(level==10)assertThat(economy.project(bot).jobs()).anySatisfy(j->{assertThat(j.kind()).isEqualTo("BUILD");assertThat(j.type()).isEqualTo("TECHNOLOGY");assertThat(j.targetLevel()).isEqualTo(2);});
    }

    @Test void existingAndQueuedSoldiersCountTowardTrainingTarget() throws Exception {
        long bot=militaryBot("VANGUARD","INFANTRY",1,true);
        jdbc.update("UPDATE player_state SET state=jsonb_set(state,'{lands,0,soldiers}','[{\"type\":\"INFANTRY\",\"tier\":1,\"count\":900}]') WHERE user_id=?",bot);
        economy.train(bot,economy.project(bot).lands().getFirst().id(),"INFANTRY",1,80);
        pilot.runDue(true);
        assertThat(economy.project(bot).jobs().stream().filter(j->j.kind().equals("TRAIN")).mapToInt(j->j.count()).sum()).isEqualTo(100);
    }

    private long militaryBot(String personality,String unit,int level,boolean technology) throws Exception {
        pilot.initializePopulation(1);
        long bot=jdbc.queryForObject("SELECT user_id FROM ai_bot",Long.class);
        jdbc.update("UPDATE ai_bot SET personality=?,next_decision_at=?",personality,Timestamp.from(clock.instant()));
        var state=mapper.readValue(jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?",String.class,bot),com.fourbanners.server.economy.PlayerState.class);
        state.money=20000;
        var land=state.lands.getFirst();land.wood=10000;land.iron=10000;land.food=10000;
        land.buildingAt(0).level=4;
        var barracks=new com.fourbanners.server.economy.PlayerState.Building();barracks.slot=1;barracks.type=com.fourbanners.server.economy.UnitType.parse(unit).building().name();barracks.level=level;land.buildings.add(barracks);
        if(technology){var tech=new com.fourbanners.server.economy.PlayerState.Building();tech.slot=2;tech.type="TECHNOLOGY";tech.level=1;land.buildings.add(tech);}
        jdbc.update("UPDATE player_state SET state=?::jsonb WHERE user_id=?",mapper.writeValueAsString(state),bot);
        return bot;
    }

    @Test void adminBulkCreationIsBoundedAndConcurrentRetriesDoNotDuplicatePlayers() throws Exception {
        var admin=player("aiAdmin");
        String endpoint="/api/admin/ai/population";
        assertThat(client().get("/api/admin/ai/status").status()).isEqualTo(401);
        assertThat(admin.get("/api/admin/ai/status").status()).isEqualTo(403);
        assertThat(admin.post(endpoint,java.util.Map.of("targetCount",7)).status()).isEqualTo(403);
        long id=admin.get("/api/me").body().at("/player/id").asLong();
        jdbc.update("UPDATE game_user SET is_admin=true WHERE id=?",id);
        assertThat(admin.post(endpoint,java.util.Map.of("targetCount",7),false).status()).isEqualTo(403);
        assertThat(admin.post(endpoint,java.util.Map.of("targetCount",0)).status()).isEqualTo(400);
        assertThat(admin.post(endpoint,java.util.Map.of("targetCount",51)).status()).isEqualTo(400);
        assertThat(admin.post(endpoint,java.util.Map.of("targetCount",1001)).status()).isEqualTo(400);
        assertThat(admin.post(endpoint,java.util.Map.of("targetCount",7,"countryId","missing-country")).status()).isEqualTo(400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_bot",Integer.class)).isZero();
        String country=admin.get("/api/me").body().at("/player/countryId").asText();
        assertThat(admin.post(endpoint,java.util.Map.of("targetCount",7,"countryId",country)).body().path("bots").asInt()).isEqualTo(7);
        assertThat(jdbc.queryForList("SELECT p.country_id FROM player_state p JOIN ai_bot b ON b.user_id=p.user_id",String.class))
                .hasSize(7).containsOnly(country);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM player_state p JOIN ai_bot b ON b.user_id=p.user_id JOIN city c ON c.id=p.home_city_id WHERE c.country_id=?",Integer.class,country)).isEqualTo(7);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->pilot.initializePopulation(10));
            var second=pool.submit(()->pilot.initializePopulation(10));
            assertThat(first.get().bots()).isEqualTo(10);
            assertThat(second.get().bots()).isEqualTo(10);
        }
        assertThat(admin.post(endpoint,java.util.Map.of("targetCount",10)).body().path("bots").asInt()).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM army WHERE user_id IN (SELECT user_id FROM ai_bot)",Integer.class)).isZero();
        var human=economy.project(id);
        for(long bot:jdbc.queryForList("SELECT user_id FROM ai_bot",Long.class)) {
            var state=economy.project(bot);
            assertThat(state.player().money()).isEqualTo(human.player().money());
            assertThat(state.leaders()).isEmpty();
            assertThat(state.lands().getFirst().soldiers()).isEqualTo(human.lands().getFirst().soldiers());
        }
        assertThat(admin.get("/api/admin/ai/status").body().path("bots")).hasSize(10);
    }

    @Test void personalitiesChooseDifferentBuildingsFromTheSameStarterResources() throws Exception {
        pilot.initializeExactlyTen();
        jdbc.update("UPDATE ai_bot SET personality=CASE ordinal WHEN 4 THEN 'BUILDER' WHEN 5 THEN 'MERCHANT' WHEN 8 THEN 'TACTICIAN' ELSE personality END");
        jdbc.update("UPDATE ai_bot SET next_decision_at=?",Timestamp.from(clock.instant()));
        pilot.runDue(false);
        for(var expected:java.util.Map.of(4,"LUMBERYARD",5,"MARKET",8,"IRON_MINE").entrySet()) {
            var plan=mapper.readTree(jdbc.queryForObject("SELECT d.plan::text FROM ai_decision d JOIN ai_bot b ON b.user_id=d.bot_user_id WHERE b.ordinal=?",String.class,expected.getKey()));
            var builds=new java.util.ArrayList<String>();
            for(var action:plan.path("actions"))if(action.path("kind").asText().equals("BUILD"))builds.add(action.at("/arguments/type").asText());
            assertThat(builds.getFirst()).isEqualTo(expected.getValue());
        }
    }

    @Test void lockedPlayerDoesNotStopOtherBotsAndItsPendingActionResumes() throws Exception {
        pilot.initializeExactlyTen();
        jdbc.update("UPDATE ai_bot SET next_decision_at=?",Timestamp.from(clock.instant()));
        long bot=jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1",Long.class);
        var locked=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        try(var holder=java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var lock=holder.submit(()->transaction.executeWithoutResult(tx->{
                jdbc.queryForObject("SELECT user_id FROM player_state WHERE user_id=? FOR UPDATE",Long.class,bot);
                locked.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}
            }));
            try {
                assertThat(locked.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                org.assertj.core.api.Assertions.assertThatThrownBy(()->pilot.runDue(true)).isInstanceOf(java.util.concurrent.CompletionException.class);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_decision WHERE status='EXECUTED'",Integer.class)).isEqualTo(9);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_decision WHERE status='RUNNING'",Integer.class)).isEqualTo(1);
            } finally {release.countDown();lock.get(5,java.util.concurrent.TimeUnit.SECONDS);}
        }
        assertThat(pilot.runDue(true).due()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_decision WHERE status='EXECUTED'",Integer.class)).isEqualTo(10);
        assertThat(economy.project(bot).leaders()).hasSize(1);
    }

    @Test void aiMakesEconomicProgressWhileBattleThreadIsOccupied() throws Exception {
        pilot.initializeExactlyTen();
        jdbc.update("UPDATE ai_bot SET next_decision_at=?",Timestamp.from(clock.instant()));
        var occupied=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
        var blocked=battleClock.submit(()->{occupied.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();}});
        try {
            assertThat(occupied.await(5,java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(aiClock.submit(()->pilot.runDue(true)).get(20,java.util.concurrent.TimeUnit.SECONDS).due()).isEqualTo(10);
            assertThat(blocked.isDone()).isFalse();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_decision WHERE status='EXECUTED'",Integer.class)).isEqualTo(10);
        } finally {release.countDown();blocked.get(5,java.util.concurrent.TimeUnit.SECONDS);}
    }

    @AfterEach
    void removeDisposableBots() {
        jdbc.update("DELETE FROM army WHERE user_id IN (SELECT id FROM game_user WHERE is_bot)");
        jdbc.update("DELETE FROM player_state WHERE user_id IN (SELECT id FROM game_user WHERE is_bot)");
        jdbc.update("DELETE FROM game_user WHERE is_bot");
    }

    @Test
    void explicitlyCreatesExactlyTenStaggeredBotsAndPersistsPrivateSnapshotsAndValidatedPlans() throws Exception {
        AiPilotService.InitResult initialized = pilot.initializeExactlyTen();
        assertThat(initialized.bots()).isEqualTo(10);
        assertThat(initialized.usernames()).hasSize(10).doesNotHaveDuplicates();
        assertThat(initialized.usernames()).allMatch(n -> n.matches("(青龍|朱雀|白虎|玄武)AI[一二三四五六七八九十]+號"));
        assertThat(initialized.usernames().getFirst()).endsWith("AI一號");
        assertThat(initialized.usernames().getLast()).endsWith("AI十號");
        var personalities=jdbc.queryForList("SELECT personality FROM ai_bot ORDER BY ordinal",String.class);
        assertThat(pilot.initializeExactlyTen()).isEqualTo(initialized);
        assertThat(jdbc.queryForList("SELECT personality FROM ai_bot ORDER BY ordinal",String.class)).isEqualTo(personalities);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM game_user WHERE is_bot", Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT user_id) FROM ai_bot", Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT extract(epoch FROM max(next_decision_at)-min(next_decision_at))::bigint FROM ai_bot",
                Long.class)).isEqualTo(AiPilotService.STAGGER.multipliedBy(9).toSeconds());
        WorldService.WorldDto publicWorld = world.world();
        long countryMembers = publicWorld.countries().stream().mapToLong(WorldService.CountryDto::playerCount).sum();
        assertThat(countryMembers).isEqualTo(publicWorld.population().human() + publicWorld.population().ai());
        assertThat(publicWorld.population().ai()).isEqualTo(10);

        jdbc.update("UPDATE ai_bot SET next_decision_at=?", Timestamp.from(clock.instant()));
        AiPilotService.RunResult dry = pilot.runDue(false);
        assertThat(dry).isEqualTo(new AiPilotService.RunResult(10, 10, false));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_decision WHERE status='DRY_RUN'", Integer.class)).isEqualTo(10);
        JsonNode snapshot = mapper.readTree(jdbc.queryForObject("SELECT snapshot::text FROM ai_decision ORDER BY id LIMIT 1", String.class));
        assertThat(snapshot.at("/privateState/lands/0/wood").isNumber()).isTrue();
        assertThat(snapshot.at("/privateState/lands/0/production/wood").isNumber()).isTrue();
        assertThat(snapshot.at("/privateState/lands/0/buildings").isArray()).isTrue();
        assertThat(snapshot.at("/privateState/jobs").isArray()).isTrue();
        assertThat(snapshot.at("/privateState/leaders").isArray()).isTrue();
        assertThat(snapshot.at("/publicWorld/routes").isArray()).isTrue();
        assertThat(snapshot.has("publicMovements")).isTrue();
        assertThat(snapshot.has("ownArmies")).isTrue();
        assertThat(snapshot.toString()).doesNotContain("password_hash");

        clock.advance(Duration.ofSeconds(1));
        jdbc.update("UPDATE ai_bot SET next_decision_at=?", Timestamp.from(clock.instant()));
        AiPilotService.RunResult executed = pilot.runDue(true);
        assertThat(executed).isEqualTo(new AiPilotService.RunResult(10, 10, true));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_decision WHERE status='EXECUTED'", Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM player_state WHERE jsonb_array_length(state->'leaders')=1", Integer.class))
                .isGreaterThanOrEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT min(next_decision_at) >= ? FROM ai_bot", Boolean.class,
                Timestamp.from(clock.instant().plus(AiPilotService.INTERVAL)))).isTrue();
    }

    @Test
    void cleanupOldDecisionsDeletesExpiredNonRunningRowsOnly() {
        pilot.initializePopulation(1);
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        var now = clock.instant();
        jdbc.update("INSERT INTO ai_decision(bot_user_id,due_at,decided_at,snapshot,plan,status) VALUES (?,?,?,'{}'::jsonb,'{}'::jsonb,'EXECUTED')",
                bot, Timestamp.from(now.minus(Duration.ofDays(4))), Timestamp.from(now.minus(Duration.ofDays(4))));
        jdbc.update("INSERT INTO ai_decision(bot_user_id,due_at,decided_at,snapshot,plan,status) VALUES (?,?,?,'{}'::jsonb,'{}'::jsonb,'DRY_RUN')",
                bot, Timestamp.from(now.minus(Duration.ofDays(3).plusMinutes(1))), Timestamp.from(now.minus(Duration.ofDays(3).plusMinutes(1))));
        jdbc.update("INSERT INTO ai_decision(bot_user_id,due_at,decided_at,snapshot,plan,status) VALUES (?,?,?,'{}'::jsonb,'{}'::jsonb,'RUNNING')",
                bot, Timestamp.from(now.minus(Duration.ofDays(5))), Timestamp.from(now.minus(Duration.ofDays(5))));
        jdbc.update("INSERT INTO ai_decision(bot_user_id,due_at,decided_at,snapshot,plan,status) VALUES (?,?,?,'{}'::jsonb,'{}'::jsonb,'EXECUTED')",
                bot, Timestamp.from(now.minus(Duration.ofDays(2))), Timestamp.from(now.minus(Duration.ofDays(2))));

        int deleted = pilot.cleanupOldDecisions();
        assertThat(deleted).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT status FROM ai_decision WHERE bot_user_id=? ORDER BY id", String.class, bot))
                .containsExactly("RUNNING", "EXECUTED");
    }

    @Test
    void runDueProcessesLargerBatchesAndStaggersAcrossThirtyMinuteCycle() {
        pilot.initializePopulation(35);
        assertThat(jdbc.queryForObject("SELECT extract(epoch FROM max(next_decision_at)-min(next_decision_at))::bigint FROM ai_bot",
                Long.class)).isLessThan(AiPilotService.INTERVAL.toSeconds());

        jdbc.update("UPDATE ai_bot SET next_decision_at=?", Timestamp.from(clock.instant()));
        assertThat(pilot.runDue(true).due()).isEqualTo(AiPilotService.RUN_BATCH_SIZE);
        assertThat(pilot.runDue(true).due()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_decision WHERE status='EXECUTED'", Integer.class)).isEqualTo(35);
    }

    @Test
    void expandsToTwentyWithoutChangingExistingPlayersOrDeadlines() {
        pilot.initializeExactlyTen();
        var before=jdbc.queryForList("SELECT b.*,p.state::text FROM ai_bot b JOIN player_state p ON p.user_id=b.user_id ORDER BY b.ordinal");
        var expanded=pilot.initializePopulation(20);
        assertThat(expanded.bots()).isEqualTo(20);
        assertThat(expanded.usernames()).hasSize(20).doesNotHaveDuplicates();
        assertThat(expanded.usernames().get(10)).endsWith("AI十一號");
        assertThat(expanded.usernames().getLast()).endsWith("AI二十號");
        assertThat(jdbc.queryForList("SELECT b.*,p.state::text FROM ai_bot b JOIN player_state p ON p.user_id=b.user_id WHERE ordinal<=10 ORDER BY b.ordinal")).isEqualTo(before);
        assertThat(pilot.initializePopulation(20)).isEqualTo(expanded);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM game_user WHERE is_bot",Integer.class)).isEqualTo(20);
        var twenty=jdbc.queryForList("SELECT b.*,p.state::text FROM ai_bot b JOIN player_state p ON p.user_id=b.user_id ORDER BY b.ordinal");
        var thirtyTwo=pilot.initializePopulation(32);
        assertThat(thirtyTwo.bots()).isEqualTo(32);
        assertThat(thirtyTwo.usernames()).hasSize(32).doesNotHaveDuplicates();
        assertThat(thirtyTwo.usernames().get(20)).endsWith("AI二十一號");
        assertThat(thirtyTwo.usernames().getLast()).endsWith("AI三十二號");
        assertThat(jdbc.queryForList("SELECT b.*,p.state::text FROM ai_bot b JOIN player_state p ON p.user_id=b.user_id WHERE ordinal<=20 ORDER BY b.ordinal")).isEqualTo(twenty);
        assertThat(pilot.initializePopulation(32)).isEqualTo(thirtyTwo);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM game_user WHERE is_bot",Integer.class)).isEqualTo(32);
    }

    @Test
    void dryRunProjectsElapsedProductionAndDueJobsWithoutSavingGameplay() throws Exception {
        pilot.initializeExactlyTen();
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        String land = economy.project(bot).lands().getFirst().id();
        economy.build(bot, land, 5, "LUMBERYARD");
        String persistedBefore = jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?", String.class, bot);
        double storedWood = mapper.readTree(persistedBefore).at("/lands/0/wood").asDouble();
        clock.advance(Duration.ofMinutes(2));
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id<>?", Timestamp.from(clock.instant().plus(AiPilotService.INTERVAL)), bot);
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant()), bot);

        assertThat(pilot.runDue(false).due()).isEqualTo(1);

        String persistedAfter = jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?", String.class, bot);
        assertThat(mapper.readTree(persistedAfter)).isEqualTo(mapper.readTree(persistedBefore));
        JsonNode projected = mapper.readTree(jdbc.queryForObject(
                "SELECT snapshot::text FROM ai_decision WHERE bot_user_id=? ORDER BY id DESC LIMIT 1", String.class, bot));
        JsonNode dryPlan = mapper.readTree(jdbc.queryForObject(
                "SELECT plan::text FROM ai_decision WHERE bot_user_id=? ORDER BY id DESC LIMIT 1", String.class, bot));
        assertThat(projected.at("/privateState/jobs")).isEmpty();
        assertThat(projected.at("/privateState/lands/0/wood").asDouble()).isGreaterThan(storedWood);
        assertThat(projected.at("/privateState/lands/0/buildings").findValuesAsText("type"))
                .contains("LUMBERYARD");
        assertThat(dryPlan.get("actions").size()).isGreaterThan(1);
        assertThat(dryPlan.get("outcomes").findValuesAsText("status")).containsOnly("PENDING");
    }

    @Test
    void botAccountsCannotAuthenticateEvenWithTheirStoredHash() {
        pilot.initializeExactlyTen();
        var human = player("botLoginControl");
        long humanId = Long.parseLong(human.get("/api/me").body().at("/player/id").asText());
        String hash = jdbc.queryForObject("SELECT password_hash FROM game_user WHERE id=?", String.class, humanId);
        String botName=jdbc.queryForObject("SELECT username FROM game_user JOIN ai_bot ON user_id=id WHERE ordinal=1",String.class);
        jdbc.update("UPDATE game_user SET password_hash=? WHERE username=?", hash,botName);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> auth.authenticate(botName, PASSWORD))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("INVALID_CREDENTIALS"));
    }
}
