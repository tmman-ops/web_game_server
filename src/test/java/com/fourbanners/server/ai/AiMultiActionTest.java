package com.fourbanners.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.economy.EconomyService;
import com.fourbanners.server.support.IntegrationTestBase;

class AiMultiActionTest extends IntegrationTestBase {
    @Autowired AiPilotService pilot;
    @Autowired EconomyService economy;
    @Autowired BalanceService balances;
    @Autowired ObjectMapper mapper;
    @Autowired com.fourbanners.server.economy.PlayerStateStore states;
    @Autowired com.fourbanners.server.world.CityArmyService armies;
    @Autowired com.fourbanners.server.world.WorldService world;
    @Autowired com.fourbanners.server.alliance.AllianceService alliances;

    @AfterEach
    void removeBots() {
        jdbc.update("DELETE FROM army WHERE user_id IN (SELECT id FROM game_user WHERE is_bot)");
        jdbc.update("DELETE FROM player_state WHERE user_id IN (SELECT id FROM game_user WHERE is_bot)");
        jdbc.update("DELETE FROM game_user WHERE is_bot");
    }

    @Test
    void allianceLeaderCanActAloneButKeepsCommitmentsAndDefendsFirst() throws Exception {
        pilot.initializePopulation(1);
        long bot=jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1",Long.class);
        var me=economy.project(bot);String home=me.lands().getFirst().cityId(),country=me.player().countryId();
        var road=world.world().routes().stream().filter(r->r.from().equals(home)||r.to().equals(home)).findFirst().orElseThrow();
        String target=road.from().equals(home)?road.to():road.from();
        String oldCountry=world.city(target).countryId();
        long group=jdbc.queryForObject("INSERT INTO alliance(name,country_id,leader_id) VALUES ('Solo test',?,?) RETURNING id",Long.class,country,bot);
        jdbc.update("INSERT INTO alliance_member(user_id,alliance_id) VALUES (?,?)",bot,group);
        var army=new com.fourbanners.server.world.CityArmy();
        army.id=java.util.UUID.randomUUID().toString();army.leaderId="solo-leader";army.ownerId=""+bot;
        army.cityId=home;army.countryId=country;army.type="INFANTRY";army.attack=100;army.food=50;
        var supplyState=states.load(bot);supplyState.lands.forEach(l->l.food=0);states.save(bot,supplyState);
        army.slots=com.fourbanners.server.world.CityArmy.distribute(1,500);
        var guard=new com.fourbanners.server.world.CityArmy();
        guard.id="solo-guard";guard.countryId="neutral";guard.cityId=target;guard.type="INFANTRY";guard.attack=100;
        guard.slots=com.fourbanners.server.world.CityArmy.distribute(1,10);
        try {
            jdbc.update("UPDATE city SET country_id=null WHERE id=?",target);
            jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb) ON CONFLICT(city_id) DO UPDATE SET armies=excluded.armies",target,mapper.writeValueAsString(List.of(guard)));
            jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",army.id,bot,army.leaderId,home,mapper.writeValueAsString(army));
            assertThat(preview(bot).path("actions").findValuesAsText("kind")).contains("ATTACK");
            army.food=49.9;jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid",mapper.writeValueAsString(army),army.id);
            assertThat(preview(bot).path("actions").findValuesAsText("kind")).doesNotContain("ATTACK","MARCH");
            army.food=75;army.slots=com.fourbanners.server.world.CityArmy.distribute(1,499);
            jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid",mapper.writeValueAsString(army),army.id);
            assertThat(preview(bot).path("actions").findValuesAsText("kind")).doesNotContain("ATTACK","MARCH");
            army.slots=com.fourbanners.server.world.CityArmy.distribute(1,500);
            jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid",mapper.writeValueAsString(army),army.id);
            long order=jdbc.queryForObject("INSERT INTO alliance_order(alliance_id,kind,city_id,arrive_at,priority,status,reason,created_at,next_review_at,expires_at) VALUES (?,'ATTACK',?, ?,3,'ACTIVE','test',?,?,?) RETURNING id",Long.class,group,target,Timestamp.from(clock.instant().plusSeconds(600)),Timestamp.from(clock.instant()),Timestamp.from(clock.instant()),Timestamp.from(clock.instant().plusSeconds(900)));
            jdbc.update("INSERT INTO alliance_assignment(order_id,user_id,army_id,route) VALUES (?,?,?::uuid,'[]'::jsonb)",order,bot,army.id);
            assertThat(preview(bot).path("actions").findValuesAsText("kind")).doesNotContain("ATTACK","MARCH");
            jdbc.update("DELETE FROM alliance_order WHERE id=?",order);
            jdbc.update("UPDATE city SET country_id=? WHERE id=?",country,target);
            guard.countryId="hostile";guard.destinationCityId=target;guard.departsAt=clock.instant();guard.arrivesAt=clock.instant().plusSeconds(600);
            // An incoming public movement is enough to motivate defence; no enemy economy is read.
            long enemy=player("incoming").get("/api/me").body().at("/player/id").asLong();
            guard.id=java.util.UUID.randomUUID().toString();guard.ownerId=""+enemy;guard.leaderId="incoming";
            jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",guard.id,enemy,guard.leaderId,home,mapper.writeValueAsString(guard));
            assertThat(preview(bot).path("actions").findValuesAsText("kind")).contains("MARCH");
            clock.advance(Duration.ofSeconds(1));
            jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
            pilot.runDue(true);
            assertThat(armies.projectedOwn(bot).stream().filter(a->a.id.equals(army.id)).findFirst().orElseThrow().destinationCityId).isEqualTo(target);
        } finally {
            jdbc.update("DELETE FROM army WHERE state->>'leaderId'='incoming'");
            jdbc.update("DELETE FROM alliance WHERE id=?",group);
            jdbc.update("DELETE FROM city_garrison WHERE city_id=?",target);
            jdbc.update("UPDATE city SET country_id=? WHERE id=?",oldCountry,target);
        }
    }

    private JsonNode preview(long bot) throws Exception {
        clock.advance(Duration.ofSeconds(1));
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
        pilot.runDue(false);
        return mapper.readTree(jdbc.queryForObject("SELECT plan::text FROM ai_decision WHERE bot_user_id=? ORDER BY id DESC LIMIT 1",String.class,bot));
    }

    @Test
    void donationsPreferOwnLandsAndAllianceRequestsButPreserveMoneyAndAvoidBattles() throws Exception {
        pilot.initializePopulation(1);
        long bot=jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1",Long.class);
        jdbc.update("UPDATE ai_bot SET personality='BALANCED' WHERE user_id=?",bot);
        var me=economy.project(bot);String home=me.lands().getFirst().cityId(),country=me.player().countryId();
        var state=states.load(bot);state.money=100000;states.save(bot,state);
        var plan=preview(bot);
        var donation=java.util.stream.StreamSupport.stream(plan.get("actions").spliterator(),false).filter(a->a.get("kind").asText().equals("DONATE")).findFirst().orElseThrow();
        assertThat(donation.at("/arguments/cityId").asText()).isEqualTo(home);
        String target=world.world().cities().stream().filter(c->country.equals(c.countryId())&&!c.id().equals(home)&&!c.battleActive()).findFirst().orElseThrow().id();
        long group=jdbc.queryForObject("INSERT INTO alliance(name,country_id,leader_id) VALUES ('Donation test',?,?) RETURNING id",Long.class,country,bot);
        jdbc.update("INSERT INTO alliance_member(user_id,alliance_id) VALUES (?,?)",bot,group);
        try {
            jdbc.update("UPDATE city SET defense_donations=0 WHERE id=?",target);
            alliances.issue(bot,group,new com.fourbanners.server.alliance.AllianceService.Request("DONATE",target,clock.instant().plusSeconds(600),5,clock.instant().plusSeconds(3600)));
            plan=preview(bot);
            donation=java.util.stream.StreamSupport.stream(plan.get("actions").spliterator(),false).filter(a->a.get("kind").asText().equals("DONATE")).findFirst().orElseThrow();
            assertThat(donation.at("/arguments/cityId").asText()).isEqualTo(target);
            long amount=donation.at("/arguments/amount").asLong();assertThat(amount).isBetween(1L,10000L);
            clock.advance(Duration.ofSeconds(1));jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
            pilot.runDue(true);
            assertThat(jdbc.queryForObject("SELECT defense_donations FROM city WHERE id=?",Long.class,target)).isEqualTo(amount);
            assertThat(states.load(bot).money).isGreaterThanOrEqualTo(10000);
            jdbc.update("INSERT INTO battle(city_id,status) VALUES (?,'RUNNING')",target);
            plan=preview(bot);
            assertThat(java.util.stream.StreamSupport.stream(plan.get("actions").spliterator(),false).filter(a->a.get("kind").asText().equals("DONATE")).map(a->a.at("/arguments/cityId").asText())).doesNotContain(target);
            state=states.load(bot);state.money=500;states.save(bot,state);
            assertThat(preview(bot).get("actions").findValuesAsText("kind")).doesNotContain("DONATE");
        } finally {
            jdbc.update("DELETE FROM battle WHERE city_id=? AND checkpoint IS NULL",target);
            jdbc.update("UPDATE city SET defense_donations=0 WHERE id=?",target);
            jdbc.update("DELETE FROM alliance WHERE id=?",group);
        }
    }

    @Test
    void expandsBeyondThreeLandsIntoTheHighestYieldFriendlyCity() throws Exception {
        pilot.initializePopulation(1);
        long bot=jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1",Long.class);
        var state=states.load(bot);state.money=100000;states.save(bot,state);
        var me=economy.project(bot);
        var country=me.player().countryId();
        for(var city:world.world().cities().stream().filter(c->country.equals(c.countryId())&&!c.id().equals(me.lands().getFirst().cityId())).limit(2).toList())
            economy.establishLand(bot,city.id());
        var candidates=world.world().cities().stream().filter(c->c.countryId()==null).limit(2).toList();
        try {
            jdbc.update("UPDATE city SET country_id=?,multiplier=1.5 WHERE id=?",country,candidates.get(0).id());
            jdbc.update("UPDATE city SET country_id=?,multiplier=3 WHERE id=?",country,candidates.get(1).id());
            var plan=preview(bot);
            var expansion=java.util.stream.StreamSupport.stream(plan.path("actions").spliterator(),false)
                    .filter(a->a.path("kind").asText().equals("ESTABLISH_LAND")).findFirst().orElseThrow();
            assertThat(expansion.at("/arguments/cityId").asText()).isEqualTo(candidates.get(1).id());
            clock.advance(Duration.ofSeconds(1));
            jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
            pilot.runDue(true);
            assertThat(economy.project(bot).lands()).hasSize(4).anySatisfy(l->assertThat(l.cityId()).isEqualTo(candidates.get(1).id()));
            state=states.load(bot);state.money=0;states.save(bot,state);
            assertThat(preview(bot).path("actions").findValuesAsText("kind")).doesNotContain("ESTABLISH_LAND");
        } finally {
            for(var city:candidates)jdbc.update("UPDATE city SET country_id=null,multiplier=? WHERE id=?",city.multiplier(),city.id());
        }
    }

    @Test
    void developsEveryOwnedLandAndDryRunsDoNotSkipTheNextLand() throws Exception {
        pilot.initializePopulation(1);
        long bot=jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1",Long.class);
        var state=states.load(bot);state.money=100000;states.save(bot,state);
        var me=economy.project(bot);
        var extra=world.world().cities().stream().filter(c->me.player().countryId().equals(c.countryId())
                && !c.id().equals(me.lands().getFirst().cityId())).limit(3).toList();
        for(var city:extra)economy.establishLand(bot,city.id());
        state=states.load(bot);
        for(var land:state.lands) {land.wood=4000;land.iron=4000;land.food=4000;}
        states.save(bot,state);
        var landIds=economy.project(bot).lands().stream().map(l->l.id()).toList();
        assertThat(landIds).hasSize(4);
        for(int round=0;round<4;round++) {
            var currentLands=economy.project(bot).lands();
            final String expectedFirst=currentLands.get(round%currentLands.size()).id();
            clock.advance(Duration.ofMinutes(30));
            jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
            // Preview must leave the persisted development focus unchanged.
            pilot.runDue(false);
            clock.advance(Duration.ofSeconds(1));
            jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
            assertThat(pilot.runDue(true).decided()).isEqualTo(1);
            var plan=mapper.readTree(jdbc.queryForObject("SELECT plan::text FROM ai_decision WHERE bot_user_id=? AND status<>'DRY_RUN' ORDER BY id DESC LIMIT 1",String.class,bot));
            var builds=new ArrayList<String>();
            for(var action:plan.get("actions")) if(action.get("kind").asText().equals("BUILD")) builds.add(action.at("/arguments/landId").asText());
            assertThat(builds).as("Round %s: %s",round,plan).isNotEmpty();
            assertThat(builds.getFirst()).isEqualTo(expectedFirst);
            if (round == 0) {
                assertThat(builds).containsAll(landIds);
            }
            assertThat(plan.get("outcomes").findValuesAsText("status")).containsOnly("SUCCEEDED");
            assertThat(economy.project(bot).jobs().stream().filter(j->"BUILD".equals(j.kind())).map(j->j.landId()).toList()).contains(expectedFirst);
        }
    }

    @Test
    void deterministicDecisionExecutesSeveralAffordableActionsOnce() throws Exception {
        pilot.initializeExactlyTen();
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        long moneyBefore = economy.project(bot).player().money();
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant()), bot);

        assertThat(pilot.runDue(true)).isEqualTo(new AiPilotService.RunResult(1, 1, true));

        JsonNode row = mapper.readTree(jdbc.queryForObject("SELECT jsonb_build_object('status',status,'plan',plan)::text "
                + "FROM ai_decision WHERE bot_user_id=?", String.class, bot));
        assertThat(row.get("status").asText()).isEqualTo("EXECUTED");
        assertThat(row.at("/plan/actions").size()).isBetween(2, AiPilotService.MAX_ACTIONS);
        assertThat(row.at("/plan/actions/0/kind").asText()).isEqualTo("RECRUIT");
        assertThat(row.at("/plan/outcomes").findValuesAsText("status")).containsOnly("SUCCEEDED");
        assertThat(economy.project(bot).leaders()).hasSize(1);
        assertThat(economy.project(bot).jobs()).hasSizeGreaterThan(1);
        assertThat(economy.project(bot).player().money()).isLessThan(moneyBefore - balances.current().recruitCost());

        String state = jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?", String.class, bot);
        assertThat(pilot.runDue(true).due()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ai_decision WHERE bot_user_id=?", Integer.class, bot)).isOne();
        assertThat(jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?", String.class, bot)).isEqualTo(state);
    }

    @Test
    void recruitsBeyondFiveWithoutAllianceOnlyWhenReservesSupportExpansion() throws Exception {
        pilot.initializePopulation(1);
        long bot=jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1",Long.class);
        jdbc.update("UPDATE ai_bot SET personality='VANGUARD' WHERE user_id=?",bot);
        for(int i=0;i<5;i++) {
            var state=states.load(bot);
            state.money=100000;
            state.recruitAvailableAt=null;
            states.save(bot,state);
            economy.recruit(bot,state.lands.getFirst().cityId);
            state=states.load(bot);
            var land=state.lands.getFirst();
            land.food=10000;
            land.soldiers.clear();
            land.soldiers.add(new com.fourbanners.server.economy.PlayerState.SoldierStack("INFANTRY",1,500));
            var leader=state.leaders.getLast();
            leader.leadership=50;
            states.save(bot,state);
            armies.form(bot,new com.fourbanners.server.world.CityArmyService.Formation(land.id,leader.id,"INFANTRY",
                    com.fourbanners.server.world.CityArmy.distribute(1,500),75L,i,10));
        }
        assertThat(alliances.membership(bot)).isNull();
        var state=states.load(bot);
        state.recruitAvailableAt=null;
        state.money=balances.current().recruitCost()*2;
        var land=state.lands.getFirst();
        land.buildings.clear();land.food=75;land.wood=land.iron=0;
        land.soldiers.clear();
        land.soldiers.add(new com.fourbanners.server.economy.PlayerState.SoldierStack("INFANTRY",1,499));
        states.save(bot,state);
        assertThat(preview(bot).path("actions").findValuesAsText("kind")).doesNotContain("RECRUIT");
        land.soldiers.clear();
        land.soldiers.add(new com.fourbanners.server.economy.PlayerState.SoldierStack("INFANTRY",1,500));
        land.food=74;
        states.save(bot,state);
        assertThat(preview(bot).path("actions").findValuesAsText("kind")).doesNotContain("RECRUIT");
        land.food=75;
        states.save(bot,state);
        assertThat(preview(bot).path("actions").findValuesAsText("kind")).contains("RECRUIT");
        jdbc.update("UPDATE ai_bot SET personality='GUARDIAN' WHERE user_id=?",bot);
        assertThat(preview(bot).path("actions").findValuesAsText("kind")).doesNotContain("RECRUIT");
        clock.advance(Duration.ofSeconds(1));
        jdbc.update("UPDATE ai_bot SET personality='VANGUARD',next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
        pilot.runDue(true);
        assertThat(economy.project(bot).leaders()).hasSize(6);
        state=states.load(bot);state.recruitAvailableAt=null;state.money=100000;
        states.save(bot,state);
        assertThat(preview(bot).path("actions").findValuesAsText("kind")).doesNotContain("RECRUIT");
    }

    @Test
    void resuppliesExistingArmiesFromLocalFoodWithoutChangingTheirSoldiers() throws Exception {
        pilot.initializePopulation(1);
        long bot=jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1",Long.class);
        var state=states.load(bot);
        var land=state.lands.getFirst();
        economy.recruit(bot,land.cityId);
        state=states.load(bot);land=state.lands.getFirst();
        state.money=0;land.food=1000;land.wood=land.iron=0;
        land.buildings.clear();
        state.leaders.getFirst().leadership=50;
        land.soldiers.add(new com.fourbanners.server.economy.PlayerState.SoldierStack("INFANTRY",1,500));
        states.save(bot,state);
        var army=armies.form(bot,new com.fourbanners.server.world.CityArmyService.Formation(land.id,state.leaders.getFirst().id,"INFANTRY",
                com.fourbanners.server.world.CityArmy.distribute(1,500),20L,10,10)).getFirst();
        assertThat(preview(bot).path("actions").findValuesAsText("kind")).contains("RESUPPLY").doesNotContain("ATTACK","MARCH");
        assertThat(armies.projectedOwn(bot).getFirst().food).isEqualTo(20);
        clock.advance(Duration.ofSeconds(1));
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
        pilot.runDue(true);
        assertThat(armies.projectedOwn(bot).getFirst().food).isEqualTo(75);
        assertThat(armies.projectedOwn(bot).getFirst().slots).isEqualTo(army.slots);
        assertThat(states.load(bot).lands.getFirst().food).isEqualTo(925);
    }

    @Test
    void hungryArmyAwayFromHomeMarchesBackToFriendlyLandToResupply() throws Exception {
        pilot.initializePopulation(1);
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        var state = states.load(bot);
        var land = state.lands.getFirst();
        String homeCity = land.cityId;
        String country = economy.project(bot).player().countryId();
        String neighbor = world.world().routes().stream()
                .map(r -> r.from().equals(homeCity) ? r.to() : r.to().equals(homeCity) ? r.from() : null)
                .filter(java.util.Objects::nonNull)
                .filter(id -> country.equals(world.city(id).countryId()) && !world.city(id).battleActive())
                .findFirst().orElseThrow();
        state.money = 0; land.food = 1000; land.wood = land.iron = 0;
        land.buildings.clear();
        states.save(bot, state);
        var army = new com.fourbanners.server.world.CityArmy();
        army.id = java.util.UUID.randomUUID().toString();
        army.leaderId = "hungry-leader";
        army.ownerId = "" + bot;
        army.cityId = neighbor;
        army.countryId = country;
        army.type = "INFANTRY";
        army.attack = 100;
        army.food = 10; // below 10 rounds (50 food for 500 soldiers)
        army.slots = com.fourbanners.server.world.CityArmy.distribute(1, 500);
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",
                army.id, bot, army.leaderId, neighbor, mapper.writeValueAsString(army));

        clock.advance(Duration.ofSeconds(1));
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant()), bot);
        pilot.runDue(true);

        var updated = armies.projectedOwn(bot).stream().filter(a -> a.id.equals(army.id)).findFirst().orElseThrow();
        assertThat(updated.destinationCityId).isEqualTo(homeCity);
        assertThat(jdbc.queryForObject("SELECT status FROM ai_decision WHERE bot_user_id=? ORDER BY id DESC LIMIT 1",
                String.class, bot)).isEqualTo("EXECUTED");
    }

    @Test
    void formationUsesActualReserveAndDryRunDoesNotSettleMarches() throws Exception {
        pilot.initializeExactlyTen();
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        var me = economy.project(bot);
        economy.recruit(bot, me.lands().getFirst().cityId());
        var state = states.load(bot);
        state.money = 0;
        var land = state.lands.getFirst(); land.wood = 0; land.iron = 0; land.food = 81;
        state.leaders.getFirst().leadership = 50;
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(19, "WAREHOUSE", 1));
        land.soldiers.add(new com.fourbanners.server.economy.PlayerState.SoldierStack("CAVALRY", 2, 537));
        states.save(bot, state);
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant()), bot);
        String before = jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?", String.class, bot);
        pilot.runDue(false);
        assertThat(jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?", String.class, bot)).isEqualTo(before);
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant().minusSeconds(1)), bot);
        pilot.runDue(true);
        var army = armies.own(bot).getFirst();
        assertThat(army.type).isEqualTo("CAVALRY");
        assertThat(army.slots).extracting(com.fourbanners.server.world.CityArmy.Slot::count).containsExactly(108L,108L,107L,107L,107L);
        assertThat(army.slots).allSatisfy(slot -> assertThat(slot.tier()).isEqualTo(2));
        assertThat(army.food).isEqualTo(81); // ceil(537 soldiers × 15 rounds × 0.01 food)
        assertThat(economy.project(bot).lands().getFirst().soldiers()).isEmpty();

        army.destinationCityId = world.world().cities().stream().filter(c -> !c.id().equals(army.cityId)).findFirst().orElseThrow().id();
        army.departsAt = clock.instant().minusSeconds(10); army.arrivesAt = clock.instant().minusSeconds(1);
        army.targetX = 5; army.targetY = 5;
        jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid", mapper.writeValueAsString(army), army.id);
        String march = jdbc.queryForObject("SELECT state::text FROM army WHERE id=?::uuid", String.class, army.id);
        int battlesBefore = jdbc.queryForObject("SELECT count(*) FROM battle", Integer.class);
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant().minusSeconds(2)), bot);
        pilot.runDue(false);
        assertThat(jdbc.queryForObject("SELECT state::text FROM army WHERE id=?::uuid", String.class, army.id)).isEqualTo(march);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM battle", Integer.class)).isEqualTo(battlesBefore);
    }

    @Test
    void deploymentPlansHalfTheArmiesAndNeutralFormationsKeepTheirTotal() throws Exception {
        pilot.initializeExactlyTen();
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        var me = economy.project(bot); String home = me.lands().getFirst().cityId();
        var route = world.world().routes().stream().filter(r -> r.from().equals(home) || r.to().equals(home)).findFirst().orElseThrow();
        String target = route.from().equals(home) ? route.to() : route.from();
        String oldCountry = world.city(target).countryId();
        jdbc.update("UPDATE city SET country_id=? WHERE id=?", me.player().countryId(), target);
        try {
            for (int i=0; i<3; i++) {
                var a = new com.fourbanners.server.world.CityArmy();
                a.id=java.util.UUID.randomUUID().toString(); a.leaderId="test-leader-"+i;
                a.ownerId=""+bot; a.cityId=home; a.countryId=me.player().countryId(); a.type="INFANTRY";
                a.slots=com.fourbanners.server.world.CityArmy.distribute(1,500);
                a.food=75;
                jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",
                        a.id,bot,a.leaderId,home,mapper.writeValueAsString(a));
            }
            jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant()), bot);
            pilot.runDue(true);
            assertThat(armies.projectedOwn(bot).stream().filter(a -> a.destinationCityId != null)).hasSize(2);
            assertThat(jdbc.queryForObject("SELECT status FROM ai_decision WHERE bot_user_id=?", String.class, bot)).isEqualTo("EXECUTED");
        } finally {
            jdbc.update("UPDATE city SET country_id=? WHERE id=?", oldCountry, target);
        }
        var neutral = world.world().cities().stream().filter(c -> c.countryId()==null).findFirst().orElseThrow();
        var guards=armies.city(neutral.id()).armies();
        assertThat(guards).hasSize(11);
        assertThat(guards).allSatisfy(a -> assertThat(a.slots).hasSize(5));
        assertThat(guards.stream().flatMap(a -> a.slots.stream()).mapToLong(com.fourbanners.server.world.CityArmy.Slot::count).sum())
                .isEqualTo(neutral.neutralSoldiers());
    }

    @Test
    void failurePreservesEarlierSpendAndMarksLaterActionsSkipped() throws Exception {
        pilot.initializeExactlyTen();
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        var before = economy.project(bot);
        String land = before.lands().getFirst().id();
        String city = before.lands().getFirst().cityId();
        List<AiPilotService.Action> actions = List.of(
                new AiPilotService.Action("RECRUIT", "valid", Map.of("cityId", city)),
                new AiPilotService.Action("BUILD", "rejected", Map.of("landId", land, "slot", 99, "type", "FARM")),
                new AiPilotService.Action("BUILD", "must skip", Map.of("landId", land, "slot", 1, "type", "FARM")));
        List<AiPilotService.Outcome> outcomes = new ArrayList<>();
        for (int i = 0; i < actions.size(); i++) outcomes.add(new AiPilotService.Outcome(i, "PENDING", null, null));
        AiPilotService.Plan plan = new AiPilotService.Plan("failure test", actions, outcomes);
        long decision = jdbc.queryForObject("INSERT INTO ai_decision(bot_user_id,due_at,decided_at,snapshot,plan,status) "
                + "VALUES (?,?,?,'{}'::jsonb,?::jsonb,'RUNNING') RETURNING id", Long.class, bot,
                Timestamp.from(clock.instant()), Timestamp.from(clock.instant()), mapper.writeValueAsString(plan));

        pilot.executeReservedDecision(decision, bot);

        var after = economy.project(bot);
        assertThat(after.player().money()).isEqualTo(before.player().money() - balances.current().recruitCost());
        assertThat(after.leaders()).hasSize(1);
        assertThat(after.jobs()).isEmpty();
        JsonNode saved = mapper.readTree(jdbc.queryForObject("SELECT plan::text FROM ai_decision WHERE id=?", String.class, decision));
        assertThat(jdbc.queryForObject("SELECT status FROM ai_decision WHERE id=?", String.class, decision)).isEqualTo("PARTIAL");
        assertThat(saved.at("/outcomes").findValuesAsText("status"))
                .containsExactly("SUCCEEDED", "FAILED", "SKIPPED");

        String unchanged = jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?", String.class, bot);
        pilot.executeReservedDecision(decision, bot);
        assertThat(jdbc.queryForObject("SELECT state::text FROM player_state WHERE user_id=?", String.class, bot)).isEqualTo(unchanged);
    }

    @Test
    void planBoundAndMalformedArgumentsAreRejectedBeforeGameplay() {
        List<AiPilotService.Action> tooMany = new ArrayList<>();
        List<AiPilotService.Outcome> outcomes = new ArrayList<>();
        for (int i = 0; i < AiPilotService.MAX_ACTIONS + 1; i++) {
            tooMany.add(new AiPilotService.Action("RECRUIT", "x", Map.of("cityId", "c")));
            outcomes.add(new AiPilotService.Outcome(i, "PENDING", null, null));
        }
        assertThatThrownBy(() -> AiPilotService.validate(new AiPilotService.Plan("too many", tooMany, outcomes)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AiPilotService.validate(new AiPilotService.Plan("bad",
                List.of(new AiPilotService.Action("BUILD", "bad", Map.of("landId", "x"))),
                new ArrayList<>(List.of(new AiPilotService.Outcome(0, "PENDING", null, null))))))
                .isInstanceOf(IllegalArgumentException.class);
        for (Number invalid : List.<Number>of(1.5, Long.MAX_VALUE)) {
            assertThatThrownBy(() -> AiPilotService.validate(new AiPilotService.Plan("bad integer",
                    List.of(new AiPilotService.Action("BUILD", "bad",
                            Map.of("landId", "x", "slot", invalid, "type", "FARM"))),
                    new ArrayList<>(List.of(new AiPilotService.Outcome(0, "PENDING", null, null))))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void runDueConcurrentlyResumesPersistedOutcomesWithoutReplayingSuccess() throws Exception {
        pilot.initializeExactlyTen();
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        var before = economy.project(bot);
        String land = before.lands().getFirst().id();
        String city = before.lands().getFirst().cityId();
        economy.recruit(bot, city); // Simulate action zero committed before a process crash.
        List<AiPilotService.Action> actions = List.of(
                new AiPilotService.Action("RECRUIT", "already committed", Map.of("cityId", city)),
                new AiPilotService.Action("BUILD", "resume here", Map.of("landId", land, "slot", 1, "type", "FARM")));
        List<AiPilotService.Outcome> outcomes = new ArrayList<>(List.of(
                new AiPilotService.Outcome(0, "SUCCEEDED", null, null),
                new AiPilotService.Outcome(1, "PENDING", null, null)));
        AiPilotService.Plan plan = new AiPilotService.Plan("resume", actions, outcomes);
        long decision = jdbc.queryForObject("INSERT INTO ai_decision(bot_user_id,due_at,decided_at,snapshot,plan,status) "
                + "VALUES (?,?,?,'{}'::jsonb,?::jsonb,'RUNNING') RETURNING id", Long.class, bot,
                Timestamp.from(clock.instant()), Timestamp.from(clock.instant()), mapper.writeValueAsString(plan));
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",
                Timestamp.from(clock.instant().plus(Duration.ofMinutes(30))), bot);

        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> pilot.runDue(true));
            var second = pool.submit(() -> pilot.runDue(true));
            first.get(); second.get();
        }

        assertThat(jdbc.queryForObject("SELECT status FROM ai_decision WHERE id=?", String.class, decision)).isEqualTo("EXECUTED");
        var after = economy.project(bot);
        assertThat(after.leaders()).hasSize(1);
        assertThat(after.jobs()).singleElement().satisfies(j -> {
            assertThat(j.kind()).isEqualTo("BUILD");
            assertThat(j.slot()).isEqualTo(1);
        });
        long expectedSpend = balances.current().recruitCost() + balances.current().building(
                com.fourbanners.server.economy.BuildingType.FARM).cost().money();
        assertThat(after.player().money()).isEqualTo(before.player().money() - expectedSpend);
        JsonNode persisted = mapper.readTree(jdbc.queryForObject("SELECT plan::text FROM ai_decision WHERE id=?", String.class, decision));
        assertThat(persisted.at("/outcomes").findValuesAsText("status")).containsExactly("SUCCEEDED", "SUCCEEDED");
    }

    @Test
    void nonSpecialistsBuildTechnologyResearchHigherTiersAndBuildWarehouseNearCapacity() throws Exception {
        pilot.initializePopulation(1);
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        jdbc.update("UPDATE ai_bot SET personality='BALANCED' WHERE user_id=?", bot);
        var state = states.load(bot);
        state.money = 50000;
        var land = state.lands.getFirst();
        land.wood = 500; land.iron = 500; land.food = 500;
        land.buildings.clear();
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(0, "MARKET", 1));
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(1, "MARKET", 1));
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(2, "MARKET", 1));
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(3, "LUMBERYARD", 1));
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(4, "LUMBERYARD", 1));
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(5, "LUMBERYARD", 1));
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(6, "LUMBERYARD", 1));
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(7, "INFANTRY_BARRACKS", 1));
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(8, "WAREHOUSE", 1));
        states.save(bot, state);

        var buildTechPlan = preview(bot);
        assertThat(buildTechPlan.path("actions").findValuesAsText("type")).contains("TECHNOLOGY");

        state = states.load(bot);
        state.money = 50000;
        land = state.lands.getFirst();
        land.wood = 500; land.iron = 500; land.food = 500;
        land.buildings.add(new com.fourbanners.server.economy.PlayerState.Building(9, "TECHNOLOGY", 1));
        states.save(bot, state);

        var inventPlan = preview(bot);
        assertThat(inventPlan.path("actions").findValuesAsText("kind")).contains("INVENT");

        state = states.load(bot);
        land = state.lands.getFirst();
        long cap = com.fourbanners.server.economy.Production.capacity(land, balances.current());
        land.wood = cap;
        land.iron = cap;
        land.food = cap;
        states.save(bot, state);
        var warehousePlan = preview(bot);
        assertThat(warehousePlan.path("actions").findValuesAsText("type")).contains("WAREHOUSE");
    }

    @Test
    void crippledArmyReinforcesFromReservesOrDisbandsToFreeLeader() throws Exception {
        pilot.initializePopulation(1);
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        var state = states.load(bot);
        var land = state.lands.getFirst();
        economy.recruit(bot, land.cityId);
        state = states.load(bot);
        land = state.lands.getFirst();
        state.money = 0; land.wood = 0; land.iron = 0; land.food = 200;
        land.buildings.clear();
        state.leaders.getFirst().leadership = 50;
        land.soldiers.clear();
        land.soldiers.add(new com.fourbanners.server.economy.PlayerState.SoldierStack("INFANTRY", 1, 600));
        states.save(bot, state);
        var army = armies.form(bot, new com.fourbanners.server.world.CityArmyService.Formation(
                land.id, state.leaders.getFirst().id, "INFANTRY",
                com.fourbanners.server.world.CityArmy.distribute(1, 200), 30L, 10, 10)).getFirst();

        clock.advance(Duration.ofSeconds(1));
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant()), bot);
        pilot.runDue(true);
        var reinforced = armies.projectedOwn(bot).stream().filter(a -> a.id.equals(army.id)).findFirst().orElseThrow();
        assertThat(reinforced.slots.stream().mapToLong(com.fourbanners.server.world.CityArmy.Slot::count).sum()).isEqualTo(600);

        // Shrink below 500 with no matching reserves -> should DISBAND and free the leader
        reinforced.slots = com.fourbanners.server.world.CityArmy.distribute(1, 100);
        jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid", mapper.writeValueAsString(reinforced), reinforced.id);
        clock.advance(Duration.ofSeconds(1));
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant()), bot);
        pilot.runDue(true);
        assertThat(armies.projectedOwn(bot)).isEmpty();
    }

    @Test
    void soloBotAttacksWeakEnemyCountryCity() throws Exception {
        pilot.initializePopulation(1);
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        jdbc.update("UPDATE ai_bot SET personality='VANGUARD' WHERE user_id=?", bot);
        var state = states.load(bot);
        var land = state.lands.getFirst();
        String myCountry = jdbc.queryForObject("SELECT country_id FROM player_state WHERE user_id=?", String.class, bot);
        String enemyCountry = world.world().countries().stream().map(com.fourbanners.server.world.WorldService.CountryDto::id)
                .filter(id -> !id.equals(myCountry)).findFirst().orElseThrow();
        String homeCityId = land.cityId;
        String enemyCity = world.world().routes().stream()
                .map(r -> r.from().equals(homeCityId) ? r.to() : r.to().equals(homeCityId) ? r.from() : null)
                .filter(id -> id != null).findFirst().orElseThrow();
        String oldOwner = world.city(enemyCity).countryId();
        try {
            jdbc.update("UPDATE city SET country_id=? WHERE id=?", enemyCountry, enemyCity);
            jdbc.update("DELETE FROM city_garrison WHERE city_id=?", enemyCity);
            String a = myCountry.compareTo(enemyCountry) < 0 ? myCountry : enemyCountry;
            String b = myCountry.compareTo(enemyCountry) < 0 ? enemyCountry : myCountry;
            jdbc.update("INSERT INTO country_relation(country_a,country_b,score) VALUES (?,?,?) "
                    + "ON CONFLICT(country_a,country_b) DO UPDATE SET score=EXCLUDED.score", a, b, -80);
            // Place one bot army at home (1000 soldiers, plenty of food) and no enemy garrison in adjacent enemyCity.
            economy.recruit(bot, land.cityId);
            state = states.load(bot);
            land = state.lands.getFirst();
            land.food = 1000;
            state.leaders.getFirst().leadership = 50;
            land.soldiers.clear();
            land.soldiers.add(new com.fourbanners.server.economy.PlayerState.SoldierStack("INFANTRY", 2, 1000));
            states.save(bot, state);
            armies.form(bot, new com.fourbanners.server.world.CityArmyService.Formation(
                    land.id, state.leaders.getFirst().id, "INFANTRY",
                    com.fourbanners.server.world.CityArmy.distribute(2, 1000), 200L, 10, 10));
            var plan = preview(bot);
            assertThat(plan.path("actions")).anySatisfy(act -> {
                assertThat(act.path("kind").asText()).isEqualTo("ATTACK");
                assertThat(act.path("arguments").path("targetCity").asText()).isEqualTo(enemyCity);
            });
        } finally {
            jdbc.update("UPDATE city SET country_id=? WHERE id=?", oldOwner, enemyCity);
            jdbc.update("DELETE FROM country_relation");
        }
    }
}
