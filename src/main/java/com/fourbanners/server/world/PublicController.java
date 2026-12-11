package com.fourbanners.server.world;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.fourbanners.server.balance.Balance;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.economy.BuildingType;
import com.fourbanners.server.economy.UnitType;

/** Anonymous endpoints: health, public map (no private economy data) and catalogue. */
@RestController
public class PublicController {

    /** {@code baseProductionPerHour} already includes {@code rules.productionMultiplier}. */
    public record BuildingCatalog(String type, String resource, double baseProductionPerHour, Balance.Cost cost, int maxLevel) {
    }

    public record UnitCatalog(String type, int tier, Balance.UnitCost cost, String building, int movement, int range) {
    }

    public record Catalog(List<BuildingCatalog> buildings, List<UnitCatalog> units, long recruitCost,
                          long recruitCooldownSeconds, long landCost, int maxLands, int maxLeaders, long baseCapacity,
                          long warehouseCapacityPerLevel, Balance.Rules rules, long revision, Balance.InventionDef invention) {
    }

    private final WorldService world;
    private final BalanceService balances;
    private final JdbcTemplate jdbc;

    public PublicController(WorldService world, BalanceService balances, JdbcTemplate jdbc) {
        this.world = world;
        this.balances = balances;
        this.jdbc = jdbc;
    }

    @GetMapping("/api/health")
    ResponseEntity<Map<String, String>> health() {
        try {
            jdbc.queryForObject("SELECT 1", Integer.class);
            return ResponseEntity.ok(Map.of("status", "UP"));
        } catch (RuntimeException e) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("status", "DOWN"));
        }
    }

    @GetMapping("/api/world")
    WorldService.WorldDto world() {
        return world.world();
    }

    @GetMapping("/api/catalog")
    Catalog catalog() {
        BalanceService.Snapshot snap = balances.snapshot();
        Balance b = snap.balance();
        List<BuildingCatalog> buildings = new ArrayList<>();
        for (BuildingType t : BuildingType.values()) {
            Balance.BuildingDef d = b.building(t);
            buildings.add(new BuildingCatalog(t.name(), t.resource(), b.effectiveProductionPerHour(t), d.cost(),
                    b.maxLevel(t)));
        }
        List<UnitCatalog> units = new ArrayList<>();
        for (UnitType t : UnitType.values()) {
            for (int tier = 1; tier <= Balance.TIERS; tier++) {
                units.add(new UnitCatalog(t.name(), tier, b.unitCost(t, tier), t.building().name(), t.movement(), t.range()));
            }
        }
        return new Catalog(buildings, units, b.recruitCost(), b.recruitCooldownSeconds(), b.landCost(), b.maxLands(),
                b.maxLeaders(), b.baseCapacity(), b.warehouseCapacityPerLevel(), b.rules(), snap.revision(), b.invention());
    }

    public record PlayerSummary(String username, String countryId, double money, int lands, int level, long kills, boolean bot) {}

    @GetMapping("/api/players")
    List<PlayerSummary> players() {
        return jdbc.query("""
            SELECT u.username, ps.country_id,
                   COALESCE((ps.state->>'money')::double precision, 0) as money,
                   COALESCE(jsonb_array_length(ps.state->'lands'), 0) as lands,
                   COALESCE((ps.state->>'kills')::bigint, 0) as kills,
                   u.is_bot
            FROM player_state ps
            JOIN game_user u ON u.id = ps.user_id
            ORDER BY u.username
            """, (rs, i) -> new PlayerSummary(
                rs.getString("username"),
                rs.getString("country_id"),
                rs.getDouble("money"),
                rs.getInt("lands"),
                com.fourbanners.server.economy.Progression.level(rs.getLong("kills"), com.fourbanners.server.economy.Progression.PLAYER_BASE),
                rs.getLong("kills"),
                rs.getBoolean("is_bot")));
    }

    public record RankEntry(String id, String name, String nameZh, String countryId, long kills,long soldiers) {
        public RankEntry(String id,String name,String nameZh,String countryId,long kills){this(id,name,nameZh,countryId,kills,0);}
    }
    public record Rankings(List<RankEntry> players, List<RankEntry> alliances, List<RankEntry> countries) {}

    @GetMapping("/api/rankings")
    public Rankings rankings() {
        var players = jdbc.query("""
            SELECT u.id::text AS id, u.username AS name, ps.country_id,
                   coalesce((ps.state->>'kills')::bigint,0) AS kills
            FROM player_state ps JOIN game_user u ON u.id=ps.user_id
            ORDER BY kills DESC, u.id
            """, (r,i)->new RankEntry(r.getString("id"),r.getString("name"),r.getString("name"),r.getString("country_id"),r.getLong("kills")));
        var alliances = jdbc.query("SELECT id::text,name,country_id,kills FROM alliance ORDER BY kills DESC,id",
            (r,i)->new RankEntry(r.getString("id"),r.getString("name"),r.getString("name"),r.getString("country_id"),r.getLong("kills")));
        var countries = jdbc.query("""
            SELECT c.id,c.name,c.name_zh,
              (SELECT coalesce(sum((p.state->>'kills')::bigint),0) FROM player_state p WHERE p.country_id=c.id) AS kills,
              (SELECT coalesce(sum((s->>'count')::bigint),0) FROM army a JOIN player_state p ON p.user_id=a.user_id, jsonb_array_elements(a.state->'slots') s WHERE p.country_id=c.id)
              + (SELECT coalesce(sum((s->>'count')::bigint),0) FROM player_state p,jsonb_array_elements(p.state->'lands') l,jsonb_array_elements(l->'soldiers') s WHERE p.country_id=c.id) AS soldiers
            FROM country c ORDER BY kills DESC,c.id
            """, (r,i)->new RankEntry(r.getString("id"),r.getString("name"),r.getString("name_zh"),r.getString("id"),r.getLong("kills"),r.getLong("soldiers")));
        return new Rankings(players,alliances,countries);
    }
}
