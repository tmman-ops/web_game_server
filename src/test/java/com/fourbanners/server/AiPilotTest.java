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
        assertThat(initialized.usernames()).containsExactly(
                "FourBannersAI01", "FourBannersAI02", "FourBannersAI03", "FourBannersAI04", "FourBannersAI05",
                "FourBannersAI06", "FourBannersAI07", "FourBannersAI08", "FourBannersAI09", "FourBannersAI10");
        assertThat(pilot.initializeExactlyTen()).isEqualTo(initialized);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM game_user WHERE is_bot", Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT user_id) FROM ai_bot", Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT extract(epoch FROM max(next_decision_at)-min(next_decision_at))::bigint FROM ai_bot",
                Long.class)).isEqualTo(Duration.ofMinutes(27).toSeconds());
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
                Timestamp.from(clock.instant().plus(Duration.ofMinutes(30))))).isTrue();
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
        jdbc.update("UPDATE game_user SET password_hash=? WHERE username='FourBannersAI01'", hash);

        org.assertj.core.api.Assertions.assertThatThrownBy(() -> auth.authenticate("FourBannersAI01", PASSWORD))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("INVALID_CREDENTIALS"));
    }
}
