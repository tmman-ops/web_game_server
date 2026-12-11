package com.fourbanners.server;

import static org.assertj.core.api.Assertions.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.support.*;
import com.fourbanners.server.world.*;
import com.fourbanners.server.battle.*;
import com.fourbanners.server.economy.PlayerStateStore;

class CityDefenseTest extends IntegrationTestBase {
    @Autowired CityDefenseService defense;
    @Autowired CityArmyService armies;
    @Autowired WorldService world;
    @Autowired BattleService battles;
    @Autowired PlayerStateStore players;
    @Autowired ObjectMapper mapper;
    ApiClient client;long user;String city,country;int neutralSoldiers;
    @BeforeEach void setupCity() {
        client=player("fort");var me=client.get("/api/me").body();
        user=me.at("/player/id").asLong();country=me.at("/player/countryId").asText();
        city=world.world().cities().stream().filter(c->c.countryId()==null&&!c.battleActive()).findFirst().orElseThrow().id();
        neutralSoldiers=world.city(city).neutralSoldiers();
        jdbc.update("UPDATE city SET country_id=? WHERE id=?",country,city);
        jdbc.update("DELETE FROM city_garrison WHERE city_id=?",city);
        var state=players.load(user);state.money=300000;players.save(user,state);
    }
    @AfterEach void cleanupCity() {
        jdbc.update("DELETE FROM battle_report WHERE city_id=?",city);
        jdbc.update("DELETE FROM battle WHERE city_id=?",city);
        jdbc.update("DELETE FROM army WHERE city_id=?",city);
        jdbc.update("DELETE FROM city_garrison WHERE city_id=?",city);
        jdbc.update("UPDATE city SET country_id=NULL,defense_donations=0,garrison_ready_at=NULL,neutral_soldiers=? WHERE id=?",neutralSoldiers,city);
    }
    private com.fourbanners.server.support.ApiClient.Response donate(Object amount) {
        return client.post("/api/cities/"+city+"/donations",Map.of("amount",amount));
    }
    @Test void donationsChargeExactlyAndUpgradeAtCumulativeThresholds() {
        assertThat(defense.status(city).level()).isEqualTo(1);
        assertThat(donate(-1).code()).isEqualTo("INVALID_DONATION");
        assertThat(donate(1.5).code()).isEqualTo("INVALID_DONATION");
        assertThat(donate(49999).status()).isEqualTo(200);
        assertThat(defense.status(city).level()).isEqualTo(1);
        assertThat(armies.city(city).armies()).isEmpty();
        assertThat(donate(1).status()).isEqualTo(200);
        var guards=armies.city(city).armies();assertThat(guards).hasSize(10);
        assertThat(guards).allSatisfy(a->assertThat(a.slots).containsExactlyElementsOf(Collections.nCopies(5,new CityArmy.Slot(1,100))));
        assertThat(donate(149999).status()).isEqualTo(200);assertThat(defense.status(city).level()).isEqualTo(2);
        assertThat(donate(1).status()).isEqualTo(200);assertThat(defense.status(city).level()).isEqualTo(3);
        guards=armies.city(city).armies();assertThat(guards).hasSize(11);
        assertThat(guards.stream().mapToLong(BattleEngine::total).sum()).isEqualTo(12000);
        assertThat(guards.stream().filter(a->a.classification.equals("NORMAL"))).allSatisfy(a->assertThat(a.slots).containsExactlyElementsOf(Collections.nCopies(5,new CityArmy.Slot(2,200))));
        assertThat(guards.stream().filter(a->a.classification.equals("ELITE"))).singleElement().satisfies(a->assertThat(a.slots).containsExactlyElementsOf(Collections.nCopies(5,new CityArmy.Slot(3,400))));
        assertThat(players.load(user).money).isEqualTo(100000);
        assertThat(donate(1).code()).isEqualTo("INVALID_DONATION");
        assertThat(client.get("/api/cities/"+city+"/defense").body().at("/level").asInt()).isEqualTo(3);
        jdbc.update("DELETE FROM city_garrison WHERE city_id=?",city);
        assertThat(armies.visibleAt(city).stream().mapToLong(BattleEngine::total).sum()).isEqualTo(12000);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM city_garrison WHERE city_id=?",Integer.class,city)).isZero();
    }
    @Test void permissionsAndConcurrentDonationsNeverOverspend() throws Exception {
        jdbc.update("UPDATE city SET country_id=NULL WHERE id=?",city);
        assertThat(donate(100).code()).isEqualTo("FRIENDLY_CITY_REQUIRED");
        assertThat(defense.status(city).level()).isEqualTo(1);
        jdbc.update("UPDATE city SET country_id=(SELECT id FROM country WHERE id<>? LIMIT 1) WHERE id=?",country,city);
        assertThat(donate(100).code()).isEqualTo("FRIENDLY_CITY_REQUIRED");
        assertThat(client.get("/api/cities/"+city+"/defense").status()).isEqualTo(200);
        jdbc.update("UPDATE city SET country_id=? WHERE id=?",country,city);
        var state=players.load(user);state.money=1000;players.save(user,state);
        try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->donate(750));var second=pool.submit(()->donate(750));
            assertThat(List.of(first.get().status(),second.get().status())).containsExactlyInAnyOrder(200,409);
        }
        assertThat(players.load(user).money).isEqualTo(250);
        assertThat(defense.status(city).donations()).isEqualTo(750);
    }
    @Test void battleLocksDonationsAndNpcRecoveryUntilThirtyMinutesAfterPeaceAndCaptureResets() throws Exception {
        assertThat(donate(50000).status()).isEqualTo(200);
        var attacker=BattleEngineTest.army(UUID.randomUUID().toString(),"enemy",0,1,1000);
        attacker.cityId=city;attacker.ownerId=""+user;attacker.leaderId="fixture";attacker.food=0;
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",attacker.id,user,attacker.leaderId,city,mapper.writeValueAsString(attacker));
        battles.startIfNeeded(city);
        var snapshot=battles.latest(city);assertThat(snapshot.state().settings.cityDefenseLevel).isEqualTo(2);
        assertThat(snapshot.roster().stream().filter(a->a.ownerId==null)).hasSize(10);
        assertThat(donate(1).code()).isEqualTo("CITY_IN_BATTLE");
        // Simulate destroyed NPCs with a recovery deadline from an earlier battle already overdue.
        jdbc.update("UPDATE city_garrison SET armies='[]'::jsonb WHERE city_id=?",city);
        jdbc.update("UPDATE city SET garrison_ready_at=? WHERE id=?",java.sql.Timestamp.from(clock.instant()),city);
        clock.advance(Duration.ofHours(1));
        assertThat(armies.city(city).armies().stream().filter(a->a.ownerId==null)).isEmpty();
        finishFixture(snapshot.id(),"DEFENDER");
        assertThat(defense.status(city).garrisonReadyAt()).isEqualTo(clock.instant().plusSeconds(1800));
        clock.advance(Duration.ofSeconds(1799));
        assertThat(armies.city(city).armies().stream().filter(a->a.ownerId==null)).isEmpty();
        // Upgrading while recovering cannot summon a fresh garrison early.
        assertThat(donate(150000).status()).isEqualTo(200);
        assertThat(armies.city(city).armies().stream().filter(a->a.ownerId==null)).isEmpty();
        clock.advance(Duration.ofSeconds(1));
        assertThat(armies.city(city).armies().stream().filter(a->a.ownerId==null).mapToLong(BattleEngine::total).sum()).isEqualTo(12000);
        // A capture settles the actual battle service transaction, clearing both level and NPCs.
        attacker.countryId=world.world().countries().stream().filter(c->!c.id().equals(country)).findFirst().orElseThrow().id();
        jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb) ON CONFLICT(id) DO UPDATE SET city_id=EXCLUDED.city_id,state=EXCLUDED.state",attacker.id,user,attacker.leaderId,city,mapper.writeValueAsString(attacker));
        battles.startIfNeeded(city);finishFixture(battles.latest(city).id(),"ATTACKER");
        assertThat(world.city(city).countryId()).isEqualTo(attacker.countryId);
        assertThat(defense.status(city).level()).isEqualTo(1);assertThat(defense.status(city).donations()).isZero();
        assertThat(armies.city(city).armies().stream().filter(a->a.ownerId==null)).isEmpty();
    }
    private void finishFixture(long id,String winner) throws Exception {
        var c=mapper.readValue(jdbc.queryForObject("SELECT checkpoint::text FROM battle WHERE id=?",String.class,id),BattleService.Checkpoint.class);
        c.state.armies.clear();c.visible.clear();c.frames.clear();c.cursor=0;
        c.state.outcome=new BattleEngine.Outcome(winner,"ELIMINATION",1);
        jdbc.update("UPDATE battle SET checkpoint=?::jsonb WHERE id=?",mapper.writeValueAsString(c),id);
        battles.tick();assertThat(battles.latest(city).status()).isEqualTo("DONE");
    }
}
