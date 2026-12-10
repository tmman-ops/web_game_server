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

    @AfterEach
    void removeBots() {
        jdbc.update("DELETE FROM army WHERE user_id IN (SELECT id FROM game_user WHERE is_bot)");
        jdbc.update("DELETE FROM player_state WHERE user_id IN (SELECT id FROM game_user WHERE is_bot)");
        jdbc.update("DELETE FROM game_user WHERE is_bot");
    }

    @Test
    void developsEveryOwnedLandAndDryRunsDoNotSkipTheNextLand() throws Exception {
        pilot.initializePopulation(1);
        long bot=jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1",Long.class);
        var state=states.load(bot);state.money=100000;states.save(bot,state);
        var me=economy.project(bot);
        var extra=world.world().cities().stream().filter(c->me.player().countryId().equals(c.countryId())
                && !c.id().equals(me.lands().getFirst().cityId())).limit(2).toList();
        for(var city:extra)economy.establishLand(bot,city.id());
        state=states.load(bot);
        for(var land:state.lands) {land.wood=4000;land.iron=4000;land.food=4000;}
        states.save(bot,state);
        var landIds=economy.project(bot).lands().stream().map(l->l.id()).toList();
        assertThat(landIds).hasSize(3);
        for(int round=0;round<4;round++) {
            clock.advance(Duration.ofMinutes(30));
            jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
            // Preview must leave the persisted development focus unchanged.
            pilot.runDue(false);
            clock.advance(Duration.ofSeconds(1));
            jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?",Timestamp.from(clock.instant()),bot);
            assertThat(pilot.runDue(true).decided()).isEqualTo(1);
            var plan=mapper.readTree(jdbc.queryForObject("SELECT plan::text FROM ai_decision WHERE bot_user_id=? AND status<>'DRY_RUN' ORDER BY id DESC LIMIT 1",String.class,bot));
            final String expected=landIds.get(round%3);
            var builds=new ArrayList<String>();
            for(var action:plan.get("actions")) if(action.get("kind").asText().equals("BUILD")) builds.add(action.at("/arguments/landId").asText());
            assertThat(builds).as("Round %s: %s",round,plan).isNotEmpty().containsOnly(expected);
            assertThat(plan.get("outcomes").findValuesAsText("status")).containsOnly("SUCCEEDED");
            assertThat(economy.project(bot).jobs().stream().filter(j->"BUILD".equals(j.kind())).map(j->j.landId()).toList()).contains(expected);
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
    void formationUsesActualReserveAndDryRunDoesNotSettleMarches() throws Exception {
        pilot.initializeExactlyTen();
        long bot = jdbc.queryForObject("SELECT user_id FROM ai_bot WHERE ordinal=1", Long.class);
        var me = economy.project(bot);
        economy.recruit(bot, me.lands().getFirst().cityId());
        var state = states.load(bot);
        state.money = 0;
        var land = state.lands.getFirst(); land.wood = 0; land.iron = 0; land.food = 27;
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
        assertThat(army.food).isEqualTo(27); // ceil(537 soldiers × 5 rounds × 0.01 food)
        assertThat(economy.project(bot).lands().getFirst().soldiers()).isEmpty();

        army.destinationCityId = world.world().cities().stream().filter(c -> !c.id().equals(army.cityId)).findFirst().orElseThrow().id();
        army.departsAt = clock.instant().minusSeconds(10); army.arrivesAt = clock.instant().minusSeconds(1);
        army.targetX = 5; army.targetY = 5;
        jdbc.update("UPDATE army SET state=?::jsonb WHERE id=?::uuid", mapper.writeValueAsString(army), army.id);
        String march = jdbc.queryForObject("SELECT state::text FROM army WHERE id=?::uuid", String.class, army.id);
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(clock.instant().minusSeconds(2)), bot);
        pilot.runDue(false);
        assertThat(jdbc.queryForObject("SELECT state::text FROM army WHERE id=?::uuid", String.class, army.id)).isEqualTo(march);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM battle", Integer.class)).isZero();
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
                a.slots=com.fourbanners.server.world.CityArmy.distribute(1,101);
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
        List<AiPilotService.Action> eleven = new ArrayList<>();
        List<AiPilotService.Outcome> outcomes = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            eleven.add(new AiPilotService.Action("RECRUIT", "x", Map.of("cityId", "c")));
            outcomes.add(new AiPilotService.Outcome(i, "PENDING", null, null));
        }
        assertThatThrownBy(() -> AiPilotService.validate(new AiPilotService.Plan("too many", eleven, outcomes)))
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
}
