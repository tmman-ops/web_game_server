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

    public record PlayerSummary(String username, String countryId, double money, int lands, int level, int kills, boolean bot) {}

    @GetMapping("/api/players")
    List<PlayerSummary> players() {
        return jdbc.query("""
            SELECT u.username, ps.country_id,
                   COALESCE((ps.state->>'money')::double precision, 0) as money,
                   COALESCE(jsonb_array_length(ps.state->'lands'), 0) as lands,
                   COALESCE((ps.state->>'level')::int, 1) as level,
                   COALESCE((ps.state->>'kills')::int, 0) as kills,
                   u.is_bot
            FROM player_state ps
            JOIN game_user u ON u.id = ps.user_id
            ORDER BY u.username
            """, (rs, i) -> new PlayerSummary(
                rs.getString("username"),
                rs.getString("country_id"),
                rs.getDouble("money"),
                rs.getInt("lands"),
                rs.getInt("level"),
                rs.getInt("kills"),
                rs.getBoolean("is_bot")));
    }
}
