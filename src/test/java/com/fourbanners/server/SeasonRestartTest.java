package com.fourbanners.server;

import static org.assertj.core.api.Assertions.*;
import com.fourbanners.server.support.*;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import java.util.*;

@org.springframework.boot.test.context.SpringBootTest(webEnvironment=org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT)
class SeasonRestartTest {
    @org.springframework.boot.test.web.server.LocalServerPort int port;
    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
    @org.springframework.beans.factory.annotation.Autowired java.time.Clock clock;
    private static final String SCHEMA=TestDb.newSchema();
    @DynamicPropertySource static void isolatedSeason(DynamicPropertyRegistry r){TestDb.properties(SCHEMA).forEach((k,v)->r.add(k,()->v));r.add("game.ai.scheduler-enabled",()->"false");r.add("game.battle.scheduler-enabled",()->"false");}
    private ApiClient player(String name){var client=new ApiClient(port);client.register(name,UUID.randomUUID().toString());return client;}
    @Test void resetArchivesHistoryPreservesAccountsAndRequiresCountryChoice() {
        var admin=player("season");var me=admin.get("/api/me").body();long id=me.at("/player/id").asLong();String city=me.at("/lands/0/cityId").asText();
        assertThat(admin.post("/api/admin/season/restart",Map.of("confirmation","season-1")).status()).isEqualTo(403);
        jdbc.update("UPDATE game_user SET is_admin=true WHERE id=?",id);
        var status=admin.get("/api/admin/season").body();String season=status.get("id").asText();
        assertThat(admin.post("/api/admin/season/restart",Map.of("confirmation",season)).code()).isEqualTo("SEASON_NOT_ENDED");
        jdbc.update("UPDATE world_meta SET ends_at=?",java.sql.Timestamp.from(clock.instant().minusSeconds(1)));
        assertThat(admin.post("/api/admin/season/restart",Map.of("confirmation","wrong")).code()).isEqualTo("CONFIRM_SEASON");
        long battle=jdbc.queryForObject("INSERT INTO battle(city_id,status) VALUES (?,'RUNNING') RETURNING id",Long.class,city);
        assertThat(admin.post("/api/admin/season/restart",Map.of("confirmation",season)).code()).isEqualTo("BATTLES_RUNNING");
        jdbc.update("UPDATE battle SET status='DONE' WHERE id=?",battle);
        jdbc.update("INSERT INTO battle_report(battle_id,user_id,city_id,created_at,report) VALUES (?,?,?,now(),?::jsonb)",battle,id,city,"{\"battleId\":"+battle+",\"marker\":\"kept\"}");
        var settings=Map.of("revision",1,"circles",40,"triangles",8,"squares",4,"spacing",80,"durationDays",14);
        assertThat(admin.post("/api/admin/season/settings",settings).status()).isEqualTo(200);
        assertThat(admin.post("/api/admin/season/settings",settings).code()).isEqualTo("STALE_REVISION");
        int accounts=jdbc.queryForObject("SELECT count(*) FROM game_user",Integer.class);
        var reset=admin.post("/api/admin/season/restart",Map.of("confirmation",season));
        assertThat(reset.status()).as(reset.body().toString()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM game_user",Integer.class)).isEqualTo(accounts);
        assertThat(admin.session().body().at("/user/admin").asBoolean()).isTrue();
        assertThat(admin.get("/api/reports").body().get(0).path("marker").asText()).isEqualTo("kept");
        assertThat(admin.post("/api/reports/"+battle+"/read",Map.of()).status()).isEqualTo(200);
        assertThat(admin.get("/api/seasons").body().get(0).get("id").asText()).isEqualTo(season);
        assertThat(admin.get("/api/me").status()).isEqualTo(404);
        assertThat(admin.get("/api/season/enrollment").body().get("needsCountry").asBoolean()).isTrue();
        var world=admin.get("/api/world").body();assertThat(world.get("cities").size()).isEqualTo(52);
        assertThat(world.at("/season/id").asText()).isNotEqualTo(season);
        String country=world.at("/countries/0/id").asText();
        assertThat(admin.post("/api/season/join",Map.of("countryId",country)).status()).isEqualTo(200);
        var fresh=admin.get("/api/me").body();assertThat(fresh.at("/player/kills").asLong()).isZero();assertThat(fresh.get("leaders").size()).isZero();assertThat(fresh.get("lands").size()).isEqualTo(1);
        assertThat(admin.post("/api/season/join",Map.of("countryId",country)).code()).isEqualTo("ALREADY_JOINED");
    }
}
