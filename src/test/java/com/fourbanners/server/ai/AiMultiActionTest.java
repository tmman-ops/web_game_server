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

    @AfterEach
    void removeBots() {
        jdbc.update("DELETE FROM army WHERE user_id IN (SELECT id FROM game_user WHERE is_bot)");
        jdbc.update("DELETE FROM player_state WHERE user_id IN (SELECT id FROM game_user WHERE is_bot)");
        jdbc.update("DELETE FROM game_user WHERE is_bot");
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
