package com.fourbanners.server;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fourbanners.server.support.ApiClient;
import com.fourbanners.server.support.TestDb;

/**
 * Starts the real application repeatedly against a dedicated schema per test (real wall clock)
 * to prove that the world, accounts, sessions, balances and pending jobs survive restarts, that
 * balance changes only apply after elapsed production was settled with the old rates, and that
 * restarts never replace an admin-published balance with a bundled or unchanged file balance.
 */
class RestartPersistenceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private String schema;

    @TempDir
    Path tmp;

    @BeforeEach
    void createSchema() {
        schema = TestDb.newSchema();
    }

    @AfterEach
    void dropSchema() {
        TestDb.dropSchema(schema);
    }

    /** Starts the server; a null balance path means "GAME_BALANCE_PATH not set". */
    private ConfigurableApplicationContext start(Path balance) {
        Map<String, Object> props = new HashMap<>(TestDb.properties(schema));
        props.put("server.port", "0");
        props.put("game.world-seed", "424242");
        props.put("game.battle.scheduler-enabled", "false");
        props.put("game.balance-path", balance == null ? "" : balance.toString());
        props.put("spring.main.banner-mode", "off");
        // Command-line arguments outrank application.properties (builder default properties do not).
        String[] args = props.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue()).toArray(String[]::new);
        return new SpringApplicationBuilder(GameServerApplication.class).run(args);
    }

    @Test
    void expansionPreservesOldWorldAndAccountAndOnlyRunsOnce() throws Exception {
        ApiClient player;
        JsonNode oldCities;
        String landId;
        try (var first = start(null)) {
            player = new ApiClient(port(first));
            player.register("expansion_user", "expansion-password");
            landId = player.get("/api/me").body().at("/lands/0/id").asText();
            var jdbc = first.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
            // Simulate an existing 100-city world, retaining its live accounts and ownership.
            jdbc.update("DELETE FROM route WHERE from_city>'city-100' OR to_city>'city-100'");
            jdbc.update("DELETE FROM city WHERE id>'city-100'");
            jdbc.update("UPDATE world_meta SET map_revision=1");
            oldCities = player.get("/api/world").body().get("cities");
        }
        JsonNode expanded;
        try (var second = start(null)) {
            ApiClient same = new ApiClient(port(second));
            player.cookies().getCookieStore().getCookies()
                    .forEach(cookie -> same.cookies().getCookieStore().add(java.net.URI.create("http://127.0.0.1"), cookie));
            expanded = same.get("/api/world").body();
            assertThat(expanded.get("cities").size()).isEqualTo(150);
            assertThat(same.get("/api/me").body().at("/lands/0/id").asText()).isEqualTo(landId);
            for (var old : oldCities) if (old.get("id").asText().compareTo("city-100")<=0) {
                assertThat(expanded.get("cities")).anySatisfy(c -> {
                    for (String field:List.of("id","name","x","y","countryId","initial")) assertThat(c.get(field)).isEqualTo(old.get(field));
                });
            }
        }
        try (var third = start(null)) {
            var again = new ApiClient(port(third)).get("/api/world").body();
            assertThat(again.get("cities")).isEqualTo(expanded.get("cities"));
            assertThat(again.get("routes")).isEqualTo(expanded.get("routes"));
        }
    }

    private static int port(ConfigurableApplicationContext ctx) {
        return Integer.parseInt(ctx.getEnvironment().getProperty("local.server.port"));
    }

    private static JsonNode defaults() throws IOException {
        try (InputStream in = RestartPersistenceTest.class.getResourceAsStream("/balance-default.json")) {
            return MAPPER.readTree(in);
        }
    }

    private Path balanceFile(String name, Consumer<ObjectNode> edit) throws IOException {
        ObjectNode node = (ObjectNode) defaults();
        edit.accept(node);
        Path p = tmp.resolve(name);
        Files.writeString(p, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(node));
        return p;
    }

    private Path balanceWithLumberRate(double rate, String name) throws IOException {
        return balanceFile(name, n -> ((ObjectNode) n.at("/buildings/LUMBERYARD")).put("baseProductionPerHour", rate));
    }

    @Test
    void stateSessionsAndOldRatesSurviveRestartWithChangedBalance() throws Exception {
        Path oldBalance = balanceWithLumberRate(60, "old.json");
        Path newBalance = balanceWithLumberRate(600, "new.json");

        String worldBefore;
        ApiClient c;
        long woodBefore;
        try (ConfigurableApplicationContext first = start(oldBalance)) {
            c = new ApiClient(port(first));
            c.register("restart_user", "restart-password-1");
            worldBefore = c.get("/api/world").body().get("cities").toString();
            JsonNode me = c.get("/api/me").body();
            woodBefore = me.at("/lands/0/wood").asLong();
            assertThat(me.at("/lands/0/production/wood").asDouble()).isEqualTo(120);
        }

        // Simulate one hour of offline time before the restart.
        rewindPlayers(3600, s -> {
        });

        try (ConfigurableApplicationContext second = start(newBalance)) {
            ApiClient same = new ApiClient(port(second));
            // Same browser cookie jar, new server process.
            c.cookies().getCookieStore().getCookies()
                    .forEach(cookie -> same.cookies().getCookieStore().add(java.net.URI.create("http://127.0.0.1"), cookie));
            ApiClient.Response session = same.session();
            assertThat(session.body().get("authenticated").asBoolean()).as("session persisted across restart").isTrue();

            JsonNode me = same.get("/api/me").body();
            // The offline hour was credited at the old 60 x 2 = 120/h rate, not the new 1200/h.
            assertThat((double) me.at("/lands/0/wood").asLong()).isCloseTo(woodBefore + 120, within(3.0));
            assertThat(me.at("/lands/0/production/wood").asDouble()).isEqualTo(1200);
            assertThat(same.get("/api/world").body().get("cities").toString()).isEqualTo(worldBefore);
            JsonNode catalog = same.get("/api/catalog").body();
            assertThat(catalog.at("/buildings/0/baseProductionPerHour").asDouble()).isEqualTo(1200);
            assertThat(catalog.get("revision").asLong()).isEqualTo(2);
        }
        assertThat(query("SELECT source FROM balance_audit WHERE new_revision = 2")).isEqualTo("FILE");
    }

    @Test
    void pendingJobsSurviveRestartAndCompleteAtTheirDeadlines() throws Exception {
        ApiClient c;
        long woodAfterQueue;
        String ironFinishes;
        try (ConfigurableApplicationContext first = start(null)) {
            c = new ApiClient(port(first));
            c.register("jobs_user", "restart-password-1");
            String land = c.get("/api/me").body().at("/lands/0/id").asText();
            assertThat(c.post("/api/lands/" + land + "/build", Map.of("slot", 1, "type", "LUMBERYARD")).status()).isEqualTo(200);
            JsonNode me = c.post("/api/lands/" + land + "/build", Map.of("slot", 6, "type", "IRON_MINE")).body();
            assertThat(me.get("jobs").size()).isEqualTo(2);
            woodAfterQueue = me.at("/lands/0/wood").asLong();
            ironFinishes = me.at("/jobs/1/finishesAt").asText();
            assertThat(me.at("/jobs/1/type").asText()).isEqualTo("IRON_MINE");
        }

        // The server was down for an hour: shift settlement and only the lumberyard job into the past.
        rewindPlayers(3600, state -> {
            ObjectNode lumber = (ObjectNode) state.get("jobs").get(0);
            assertThat(lumber.get("type").asText()).isEqualTo("LUMBERYARD");
            lumber.put("startedAt", Instant.parse(lumber.get("startedAt").asText()).minusSeconds(3600).toString());
            lumber.put("finishesAt", Instant.parse(lumber.get("finishesAt").asText()).minusSeconds(3600).toString());
        });

        try (ConfigurableApplicationContext second = start(null)) {
            ApiClient same = new ApiClient(port(second));
            c.cookies().getCookieStore().getCookies()
                    .forEach(cookie -> same.cookies().getCookieStore().add(java.net.URI.create("http://127.0.0.1"), cookie));
            JsonNode me = same.get("/api/me").body();
            assertThat(me.get("jobs").size()).as("the job not yet due is kept").isEqualTo(1);
            assertThat(me.at("/jobs/0/finishesAt").asText()).isEqualTo(ironFinishes);
            boolean hasLumber = false;
            for (JsonNode b : me.at("/lands/0/buildings")) {
                hasLumber |= b.get("slot").asInt() == 1 && b.get("type").asText().equals("LUMBERYARD") && b.get("level").asInt() == 1;
            }
            assertThat(hasLumber).as("overdue job completed after restart").isTrue();
            // 1 h at 120/h from the old lumberyard plus 59 min at 120/h from the new one.
            assertThat((double) me.at("/lands/0/wood").asLong()).isCloseTo(woodAfterQueue + 120 + 118, within(3.0));
            assertThat(same.get("/api/me").body().at("/lands/0/buildings").size()).isEqualTo(6);
        }
    }

    @Test
    void legacyBalanceWithoutRulesSettlesAtSingleRateBeforeUpgrading() throws Exception {
        ApiClient c;
        long woodBefore;
        try (ConfigurableApplicationContext first = start(null)) {
            c = new ApiClient(port(first));
            c.register("legacy_user", "restart-password-1");
            woodBefore = c.get("/api/me").body().at("/lands/0/wood").asLong();
        }
        // Recreate a pre-rules database: the stored balance has no "rules" (single production rate).
        execute("UPDATE balance_state SET balance = balance - 'rules', revision = 1");
        rewindPlayers(3600, s -> {
        });

        try (ConfigurableApplicationContext second = start(null)) {
            ApiClient same = new ApiClient(port(second));
            c.cookies().getCookieStore().getCookies()
                    .forEach(cookie -> same.cookies().getCookieStore().add(java.net.URI.create("http://127.0.0.1"), cookie));
            JsonNode me = same.get("/api/me").body();
            // The offline hour is credited at the legacy 60/h, not retroactively doubled.
            assertThat((double) me.at("/lands/0/wood").asLong()).isCloseTo(woodBefore + 60, within(3.0));
            assertThat(me.at("/lands/0/production/wood").asDouble()).isEqualTo(120);
            JsonNode catalog = same.get("/api/catalog").body();
            assertThat(catalog.get("revision").asLong()).isEqualTo(2);
            assertThat(catalog.at("/rules/productionMultiplier").asDouble()).isEqualTo(2);
        }
        assertThat(query("SELECT source FROM balance_audit WHERE new_revision = 2")).isEqualTo("UPGRADE");
        assertThat(query("SELECT ((old_balance -> 'rules') IS NOT NULL)::text FROM balance_audit WHERE new_revision = 2")).isEqualTo("false");
    }

    @Test
    void historicalNamesPreserveLeaderStatsAndRunningBattleFrames() throws Exception {
        Flyway.configure().dataSource(TestDb.URL, TestDb.USERNAME, TestDb.PASSWORD)
                .schemas(schema).defaultSchema(schema).target("25").load().migrate();
        execute("INSERT INTO country VALUES ('azure','Azure','青龍','#00f',0)");
        execute("INSERT INTO city(id,name,name_zh,x,y,country_id,multiplier,initial,neutral_soldiers,sort_order) VALUES ('home','Home','家',100,100,'azure',1,true,0,0)");
        execute("INSERT INTO game_user(username,password_hash) VALUES ('names','x')");
        execute("""
                INSERT INTO player_state(user_id,country_id,home_city_id,state)
                SELECT id,'azure','home','{"money":123,"leaders":[
                  {"id":"a","rarity":"A","name":"Old A","nameZh":"舊甲","attack":87,"level":4},
                  {"id":"b","rarity":"B","name":"Old B","nameZh":"舊乙","attack":63,"level":2},
                  {"id":"c","rarity":"C","name":"Old C","nameZh":"舊丙"},
                  {"id":"s","rarity":"S","name":"Old S","nameZh":"舊特"}]}'::jsonb FROM game_user
                """);
        execute("""
                INSERT INTO army(id,user_id,leader_id,city_id,state)
                SELECT '00000000-0000-0000-0000-000000000001',id,'a','home',
                  jsonb_build_object('ownerId',id::text,'leaderId','a','name','Old A','food',75,'slots','[{"tier":2,"count":123}]'::jsonb) FROM game_user
                """);
        execute("INSERT INTO battle(city_id,status,checkpoint) SELECT 'home','RUNNING',jsonb_build_object('round',7,'visible',jsonb_build_array(state),'state',jsonb_build_object('armies',jsonb_build_array(state))) FROM army");
        String before=query("SELECT state::text FROM player_state");
        var flyway=Flyway.configure().dataSource(TestDb.URL, TestDb.USERNAME, TestDb.PASSWORD)
                .schemas(schema).defaultSchema(schema).load();
        flyway.migrate();
        var old=MAPPER.readTree(before);
        var player=MAPPER.readTree(query("SELECT state::text FROM player_state"));
        var pool=com.fourbanners.server.economy.HistoricalLeaderNames.NAMES.stream().map(com.fourbanners.server.economy.HistoricalLeaderNames.Name::chinese).toList();
        for(int i:new int[]{0,1,3}) {
            assertThat(pool).contains(player.at("/leaders/"+i+"/nameZh").asText());
            var expected=(ObjectNode)old.at("/leaders/"+i).deepCopy();
            expected.set("name",player.at("/leaders/"+i+"/name"));
            expected.set("nameZh",player.at("/leaders/"+i+"/nameZh"));
            assertThat(player.at("/leaders/"+i)).isEqualTo(expected);
        }
        assertThat(player.at("/leaders/2")).isEqualTo(old.at("/leaders/2"));
        assertThat(player.get("money")).isEqualTo(old.get("money"));
        var army=MAPPER.readTree(query("SELECT state::text FROM army"));
        assertThat(army.get("name")).isEqualTo(player.at("/leaders/0/name"));
        assertThat(army.get("leaderRarity").asText()).isEqualTo("A");
        assertThat(army.at("/slots/0/count").asInt()).isEqualTo(123);
        assertThat(army.get("food").asInt()).isEqualTo(75);
        var checkpoint=MAPPER.readTree(query("SELECT checkpoint::text FROM battle"));
        assertThat(checkpoint.get("round").asInt()).isEqualTo(7);
        assertThat(checkpoint.at("/visible/0")).isEqualTo(army);
        assertThat(checkpoint.at("/state/armies/0")).isEqualTo(army);
        String after=query("SELECT state::text FROM player_state");
        flyway.migrate();
        assertThat(query("SELECT state::text FROM player_state")).isEqualTo(after);
    }

    @Test
    void neutralRebalancePreservesOwnedCitiesAndActiveBattles() throws Exception {
        Flyway.configure().dataSource(TestDb.URL, TestDb.USERNAME, TestDb.PASSWORD)
                .schemas(schema).defaultSchema(schema).target("12").load().migrate();
        execute("INSERT INTO country VALUES ('azure','Azure','青龍','#00f',0)");
        execute("INSERT INTO city VALUES ('circle','Circle','圓',100,100,null,1,false,300,0),"
                + "('triangle','Triangle','三角',200,100,null,1.5,false,700,1),"
                + "('square','Square','方',300,100,null,3,false,2500,2),"
                + "('owned','Owned','領地',400,100,'azure',1,false,0,3),"
                + "('active','Active','交戰',500,100,null,1,false,450,4)");
        execute("INSERT INTO city_garrison SELECT id,'[{\"id\":\"existing\"}]'::jsonb FROM city");
        execute("INSERT INTO battle(city_id,status,checkpoint) VALUES ('active','RUNNING','{\"keep\":true}')");
        Flyway.configure().dataSource(TestDb.URL, TestDb.USERNAME, TestDb.PASSWORD)
                .schemas(schema).defaultSchema(schema).load().migrate();
        assertThat(query("SELECT string_agg(neutral_soldiers::text,',' ORDER BY sort_order) FROM city"))
                .isEqualTo("2000,6000,15000,0,450");
        assertThat(query("SELECT string_agg(city_id,',' ORDER BY city_id) FROM city_garrison")).isEqualTo("active,owned");
        assertThat(query("SELECT checkpoint->>'keep' FROM battle WHERE city_id='active'")).isEqualTo("true");
        assertThat(query("SELECT armies->0->>'id' FROM city_garrison WHERE city_id='owned'")).isEqualTo("existing");
    }

    @Test void soldierCompensationIsOnceOnlyAndKeepsDeployedArmiesAndDeadlines() throws Exception {
        var flyway=Flyway.configure().dataSource(TestDb.URL,TestDb.USERNAME,TestDb.PASSWORD).schemas(schema).defaultSchema(schema);
        flyway.target("18").load().migrate();
        execute("INSERT INTO country VALUES ('azure','Azure','青龍','#00f',0)");
        execute("INSERT INTO city VALUES ('home','Home','家',100,100,'azure',1,true,0,0),('away','Away','外',200,100,null,1,false,2000,1)");
        execute("INSERT INTO game_user(username,password_hash) VALUES ('compensation','x')");
        execute("INSERT INTO player_state(user_id,country_id,home_city_id,state) SELECT id,'azure','home','{\"money\":123,\"leaders\":[{\"leadership\":50}],\"lands\":[{\"cityId\":\"home\",\"soldiers\":[{\"type\":\"INFANTRY\",\"tier\":1,\"count\":7}]}],\"jobs\":[{\"kind\":\"TRAIN\",\"count\":13,\"finishesAt\":\"2027-01-01T00:00:00Z\"},{\"kind\":\"BUILD\",\"targetLevel\":2}]}'::jsonb FROM game_user");
        execute("INSERT INTO army(id,user_id,leader_id,city_id,state) SELECT '00000000-0000-0000-0000-000000000001',id,'leader','away','{\"type\":\"INFANTRY\",\"food\":99,\"slots\":[{\"tier\":1,\"count\":11},{\"tier\":2,\"count\":3}]}'::jsonb FROM game_user");
        execute("INSERT INTO city_garrison VALUES ('away','[{\"count\":2000}]')");
        execute("INSERT INTO battle(city_id,status,checkpoint) VALUES ('away','RUNNING','{\"keep\":true}')");
        execute("INSERT INTO balance_state(id,balance,loaded_at) VALUES(1,'{\"units\":{\"INFANTRY\":{\"tiers\":[{\"money\":1,\"wood\":11,\"iron\":2,\"food\":5}]}}}',now())");
        String armyBefore=query("SELECT state::text FROM army");
        Flyway.configure().dataSource(TestDb.URL,TestDb.USERNAME,TestDb.PASSWORD).schemas(schema).defaultSchema(schema).target("19").load().migrate();
        var result=MAPPER.readTree(query("SELECT state::text FROM player_state"));
        assertThat(result.at("/lands/0/soldiers/0/count").asLong()).isEqualTo(79); // 7×5 + 11×4
        assertThat(result.at("/lands/0/soldiers/1/count").asLong()).isEqualTo(12);
        assertThat(result.at("/jobs/0/count").asInt()).isEqualTo(65);
        assertThat(result.at("/jobs/0/finishesAt").asText()).isEqualTo("2027-01-01T00:00:00Z");
        assertThat(result.at("/jobs/1/targetLevel").asInt()).isEqualTo(2);
        assertThat(result.at("/money").asInt()).isEqualTo(123);
        assertThat(result.at("/leaders/0/leadership").asInt()).isEqualTo(50);
        assertThat(query("SELECT state::text FROM army")).isEqualTo(armyBefore);
        assertThat(query("SELECT armies->0->>'count' FROM city_garrison")).isEqualTo("2000");
        assertThat(query("SELECT checkpoint->>'keep' FROM battle")).isEqualTo("true");
        assertThat(MAPPER.readTree(query("SELECT balance::text FROM balance_state")).at("/units/INFANTRY/tiers/0/wood").asDouble()).isEqualTo(2.2);
        execute("UPDATE balance_state SET balance=jsonb_set(balance,'{rules}','{\"trainingSecondsPerSoldier\":7,\"buildingSecondsPerLevel\":61}')");
        Flyway.configure().dataSource(TestDb.URL,TestDb.USERNAME,TestDb.PASSWORD).schemas(schema).defaultSchema(schema).load().migrate();
        assertThat(MAPPER.readTree(query("SELECT state::text FROM player_state"))).isEqualTo(result);
        var balance=MAPPER.readTree(query("SELECT balance::text FROM balance_state"));
        assertThat(balance.at("/units/INFANTRY/tiers/0/wood").asDouble()).isEqualTo(6.6);
        assertThat(balance.at("/rules/trainingSecondsPerSoldier").asInt()).isEqualTo(35);
        assertThat(balance.at("/rules/buildingSecondsPerLevel").asInt()).isEqualTo(61);
        assertThat(query("SELECT state::text FROM army")).isEqualTo(armyBefore);
        Flyway.configure().dataSource(TestDb.URL,TestDb.USERNAME,TestDb.PASSWORD).schemas(schema).defaultSchema(schema).load().migrate();
        assertThat(MAPPER.readTree(query("SELECT balance::text FROM balance_state"))).isEqualTo(balance);
        assertThat(MAPPER.readTree(query("SELECT state::text FROM player_state"))).isEqualTo(result);
    }

    @Test
    void migrationFromV1KeepsUsersAndUpgradesTheStoredBalance() throws Exception {
        Flyway.configure().dataSource(TestDb.URL, TestDb.USERNAME, TestDb.PASSWORD)
                .schemas(schema).defaultSchema(schema).target("1").load().migrate();
        ObjectNode legacy = (ObjectNode) defaults();
        legacy.remove("rules");
        // A V1-era balance predates land defaults and inventions as well.
        legacy.remove("landDefaults");
        legacy.remove("invention");
        legacy.put("landCost", 777);
        execute("INSERT INTO game_user (username, password_hash) VALUES ('old_timer', 'x')");
        try (Connection conn = TestDb.connect();
             PreparedStatement ps = conn.prepareStatement("INSERT INTO " + schema + ".balance_state (id, balance, loaded_at) "
                     + "VALUES (1, ?::jsonb, now())")) {
            ps.setString(1, MAPPER.writeValueAsString(legacy));
            ps.executeUpdate();
        }

        try (ConfigurableApplicationContext app = start(null)) {
            JsonNode catalog = new ApiClient(port(app)).get("/api/catalog").body();
            assertThat(catalog.get("landCost").asLong()).as("stored values kept, not bundled defaults").isEqualTo(777);
            assertThat(catalog.get("revision").asLong()).isEqualTo(4);
            assertThat(catalog.at("/rules/resourceMaxLevel").asInt()).isEqualTo(10);
            assertThat(catalog.at("/rules/militaryMaxLevel").asInt()).isEqualTo(10);
        }
        assertThat(query("SELECT (balance -> 'landDefaults' ->> 'wood') FROM balance_state WHERE id = 1")).isEqualTo("500");
        assertThat(query("SELECT jsonb_array_length(balance -> 'invention' -> 'tiers')::text FROM balance_state WHERE id = 1")).isEqualTo("4");
        assertThat(query("SELECT is_admin::text FROM game_user WHERE username = 'old_timer'")).isEqualTo("false");
    }

    @Test
    void restartsKeepAdminEditsUnlessTheBalanceFileActuallyChanges() throws Exception {
        Path fileA = balanceWithLumberRate(60, "a.json");
        try (ConfigurableApplicationContext app = start(fileA)) {
            ApiClient admin = new ApiClient(port(app));
            admin.register("file_admin", "restart-password-1");
            execute("UPDATE game_user SET is_admin = TRUE WHERE username = 'file_admin'");
            JsonNode env = admin.get("/api/admin/balance").body();
            assertThat(env.get("revision").asLong()).isEqualTo(1);
            ObjectNode edited = env.get("balance").deepCopy();
            edited.put("landCost", 1234);
            ObjectNode body = MAPPER.createObjectNode();
            body.put("revision", 1);
            body.set("balance", edited);
            ApiClient.Response r = admin.post("/api/admin/balance", body);
            assertThat(r.status()).as("%s", r.body()).isEqualTo(200);
            assertThat(r.body().get("revision").asLong()).isEqualTo(2);
        }
        // Same file again (even reformatted) and no file at all: the admin edit survives.
        Files.writeString(fileA, MAPPER.writeValueAsString(MAPPER.readTree(fileA.toFile())));
        for (Path p : new Path[] {fileA, null}) {
            try (ConfigurableApplicationContext app = start(p)) {
                JsonNode catalog = new ApiClient(port(app)).get("/api/catalog").body();
                assertThat(catalog.get("landCost").asLong()).as("restart with %s", p).isEqualTo(1234);
                assertThat(catalog.get("revision").asLong()).isEqualTo(2);
            }
        }
        // An operator-edited file is applied once, as a new audited revision.
        Path fileB = balanceFile("b.json", n -> n.put("landCost", 999));
        for (int i = 0; i < 2; i++) {
            try (ConfigurableApplicationContext app = start(fileB)) {
                JsonNode catalog = new ApiClient(port(app)).get("/api/catalog").body();
                assertThat(catalog.get("landCost").asLong()).isEqualTo(999);
                assertThat(catalog.get("revision").asLong()).isEqualTo(3);
            }
        }
        assertThat(query("SELECT source FROM balance_audit WHERE new_revision = 3")).isEqualTo("FILE");
        assertThat(query("SELECT count(*)::text FROM balance_audit")).isEqualTo("3");
    }

    @Test
    void invalidBalanceFilePreventsStartup() throws Exception {
        Path bad = balanceFile("bad.json", n -> n.put("landCost", -5));
        assertThatThrownBy(() -> start(bad).close()).hasStackTraceContaining("landCost");
        Path noRules = balanceFile("norules.json", n -> n.remove("rules"));
        assertThatThrownBy(() -> start(noRules).close()).hasStackTraceContaining("rules");
    }

    @Test
    void runningBattleResumesItsCheckpointAfterApplicationRestart() throws Exception {
        String city;
        String report;
        long id, user;
        String country;
        try (var first=start(null)) {
            var client=new ApiClient(port(first)); client.register("battle_restart", "restart-password-1");
            var me=client.get("/api/me").body(); user=me.at("/player/id").asLong(); country=me.at("/player/countryId").asText();
            var world=first.getBean(com.fourbanners.server.world.WorldService.class);
            city=world.world().cities().stream().filter(c->c.countryId()==null).findFirst().orElseThrow().id();
            var a=BattleEngineTest.army(java.util.UUID.randomUUID().toString(),country,9,4,1000,1000,1000,1000,1000);
            a.cityId=city;a.ownerId=""+user;a.leaderId=java.util.UUID.randomUUID().toString();a.speed=90;
            var d=BattleEngineTest.army("guard","neutral",10,1,7,9,11,13,17);d.cityId=city;
            var jdbc=first.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
            jdbc.update("INSERT INTO army(id,user_id,leader_id,city_id,state) VALUES (?::uuid,?,?,?,?::jsonb)",a.id,user,a.leaderId,city,MAPPER.writeValueAsString(a));
            jdbc.update("INSERT INTO city_garrison(city_id,armies) VALUES (?,?::jsonb)",city,MAPPER.writeValueAsString(java.util.List.of(d)));
            var battles=first.getBean(com.fourbanners.server.battle.BattleService.class);battles.tick();
            id=battles.latest(city).id();assertThat(battles.latest(city).status()).isEqualTo("RUNNING");
            jdbc.update("UPDATE battle SET next_action_at=now()-interval '1 minute' WHERE id=?",id);battles.tick();
            assertThat(battles.latest(city).event().get("kind")).isEqualTo("ATTACK");
        }
        try (var second=start(null)) {
            var battles=second.getBean(com.fourbanners.server.battle.BattleService.class);
            var jdbc=second.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
            assertThat(battles.latest(city).id()).isEqualTo(id);
            assertThat(battles.latest(city).event().get("kind")).isEqualTo("ATTACK");
            for(int n=0;n<10 && battles.latest(city).status().equals("RUNNING");n++) {
                jdbc.update("UPDATE battle SET next_action_at=now()-interval '1 minute' WHERE id=?",id);battles.tick();
            }
            assertThat(battles.latest(city).status()).isEqualTo("DONE");
            assertThat(second.getBean(com.fourbanners.server.world.WorldService.class).city(city).countryId()).isEqualTo(country);
            assertThat(jdbc.queryForObject("SELECT (state->>'kills')::bigint FROM player_state WHERE user_id=?",Long.class,user)).isEqualTo(57);
            battles.tick();assertThat(battles.latest(city).id()).isEqualTo(id);
            report=jdbc.queryForObject("SELECT report::text FROM battle_report WHERE battle_id=? AND user_id=?",String.class,id,user);
        }
        try(var third=start(null)) {
            third.getBean(com.fourbanners.server.battle.BattleService.class).tick();
            var jdbc=third.getBean(org.springframework.jdbc.core.JdbcTemplate.class);
            assertThat(jdbc.queryForObject("SELECT report::text FROM battle_report WHERE battle_id=? AND user_id=?",String.class,id,user)).isEqualTo(report);
            assertThat(jdbc.queryForObject("SELECT (state->>'kills')::bigint FROM player_state WHERE user_id=?",Long.class,user)).isEqualTo(57);
        }
    }

    /** Shifts every player's settlement instant into the past and lets {@code edit} adjust the state. */
    private void rewindPlayers(long seconds, Consumer<ObjectNode> edit) throws Exception {
        try (Connection conn = TestDb.connect();
             PreparedStatement sel = conn.prepareStatement("SELECT user_id, state::text FROM " + schema + ".player_state");
             PreparedStatement upd = conn.prepareStatement("UPDATE " + schema + ".player_state SET state = ?::jsonb WHERE user_id = ?");
             ResultSet rs = sel.executeQuery()) {
            int n = 0;
            while (rs.next()) {
                ObjectNode state = (ObjectNode) MAPPER.readTree(rs.getString(2));
                state.put("settledAt", Instant.now().minusSeconds(seconds).toString());
                edit.accept(state);
                upd.setString(1, MAPPER.writeValueAsString(state));
                upd.setLong(2, rs.getLong(1));
                n += upd.executeUpdate();
            }
            assertThat(n).isEqualTo(1);
        }
    }

    private void execute(String sql) throws SQLException {
        try (Connection conn = TestDb.connect()) {
            try (PreparedStatement sp = conn.prepareStatement("SET search_path TO " + schema)) {
                sp.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.execute();
            }
        }
    }

    private String query(String sql) throws SQLException {
        try (Connection conn = TestDb.connect()) {
            try (PreparedStatement sp = conn.prepareStatement("SET search_path TO " + schema)) {
                sp.execute();
            }
            try (PreparedStatement ps = conn.prepareStatement(sql); ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getString(1) : null;
            }
        }
    }
}
