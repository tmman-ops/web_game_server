package com.fourbanners.server.balance;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fourbanners.server.economy.BuildingType;
import com.fourbanners.server.economy.UnitType;

/**
 * Startup-configurable economy balance. Loaded from {@code GAME_BALANCE_PATH} (or the bundled
 * defaults) and validated; every numeric value must be finite, non-negative and bounded.
 */
public record Balance(
        long landCost,
        int maxLands,
        int maxLeaders,
        long recruitCost,
        long recruitCooldownSeconds,
        long baseCapacity,
        long warehouseCapacityPerLevel,
        List<Long> dailyMoneyByLevel,
        Map<String, BuildingDef> buildings,
        Map<String, UnitDef> units,
        Starter starter,
        Map<String, Double> rarityWeights,
        Map<String, LeaderProfile> leaderProfiles) {

    public static final int MAX_BUILDING_LEVEL = 4;
    public static final int SLOTS = 16;
    public static final int TIERS = 4;
    public static final List<String> RARITIES = List.of("S", "A", "B", "C", "D", "E");

    static final long MAX_AMOUNT = 1_000_000_000L;
    static final double MAX_RATE = 1_000_000d;

    public record Cost(long money, long wood, long iron, long food) {
        public Cost times(long factor) {
            return new Cost(money * factor, wood * factor, iron * factor, food * factor);
        }
    }

    public record BuildingDef(double baseProductionPerHour, Cost cost) {
    }

    public record UnitDef(List<Cost> tiers) {
    }

    public record StarterBuilding(int slot, String type, int level) {
    }

    public record Starter(long money, long wood, long iron, long food, List<StarterBuilding> buildings) {
    }

    public record LeaderProfile(int statMin, int statMax, double growthMin, double growthMax) {
    }

    public BuildingDef building(BuildingType type) {
        return buildings.get(type.name());
    }

    public Cost unitCost(UnitType type, int tier) {
        return units.get(type.name()).tiers().get(tier - 1);
    }

    public long dailyMoney(int level) {
        int idx = Math.min(Math.max(level, 1), dailyMoneyByLevel.size()) - 1;
        return dailyMoneyByLevel.get(idx);
    }

    /** Throws {@link IllegalStateException} describing the first invalid value. */
    public void validate() {
        amount("landCost", landCost);
        range("maxLands", maxLands, 1, 15);
        range("maxLeaders", maxLeaders, 1, 20);
        amount("recruitCost", recruitCost);
        range("recruitCooldownSeconds", recruitCooldownSeconds, 0, 30L * 24 * 3600);
        amount("baseCapacity", baseCapacity);
        amount("warehouseCapacityPerLevel", warehouseCapacityPerLevel);
        require(dailyMoneyByLevel != null && !dailyMoneyByLevel.isEmpty() && dailyMoneyByLevel.size() <= 1000,
                "dailyMoneyByLevel must contain 1..1000 entries");
        for (int i = 0; i < dailyMoneyByLevel.size(); i++) {
            require(dailyMoneyByLevel.get(i) != null, "dailyMoneyByLevel[" + i + "] is null");
            amount("dailyMoneyByLevel[" + i + "]", dailyMoneyByLevel.get(i));
        }

        require(buildings != null, "buildings missing");
        require(buildings.keySet().equals(names(BuildingType.values())),
                "buildings must define exactly " + names(BuildingType.values()));
        for (BuildingType t : BuildingType.values()) {
            BuildingDef def = buildings.get(t.name());
            require(def != null, "buildings." + t + " missing");
            rate("buildings." + t + ".baseProductionPerHour", def.baseProductionPerHour());
            require(t.resource() != null || def.baseProductionPerHour() == 0,
                    "buildings." + t + " does not produce; baseProductionPerHour must be 0");
            cost("buildings." + t + ".cost", def.cost());
        }

        require(units != null, "units missing");
        require(units.keySet().equals(names(UnitType.values())), "units must define exactly " + names(UnitType.values()));
        for (UnitType t : UnitType.values()) {
            UnitDef def = units.get(t.name());
            require(def != null && def.tiers() != null && def.tiers().size() == TIERS,
                    "units." + t + ".tiers must contain exactly " + TIERS + " costs");
            for (int i = 0; i < TIERS; i++) {
                cost("units." + t + ".tiers[" + i + "]", def.tiers().get(i));
            }
        }

        require(starter != null, "starter missing");
        amount("starter.money", starter.money());
        amount("starter.wood", starter.wood());
        amount("starter.iron", starter.iron());
        amount("starter.food", starter.food());
        require(starter.buildings() != null && starter.buildings().size() <= SLOTS, "starter.buildings invalid");
        Set<Integer> slots = new HashSet<>();
        for (StarterBuilding b : starter.buildings()) {
            require(b != null, "starter.buildings contains null");
            range("starter.buildings.slot", b.slot(), 0, SLOTS - 1);
            require(slots.add(b.slot()), "starter.buildings slot " + b.slot() + " used twice");
            require(BuildingType.parse(b.type()) != null, "starter.buildings type " + b.type() + " unknown");
            range("starter.buildings.level", b.level(), 1, MAX_BUILDING_LEVEL);
        }

        require(rarityWeights != null && rarityWeights.keySet().equals(Set.copyOf(RARITIES)),
                "rarityWeights must define exactly " + RARITIES);
        double total = 0;
        for (String r : RARITIES) {
            Double w = rarityWeights.get(r);
            require(w != null, "rarityWeights." + r + " missing");
            rate("rarityWeights." + r, w);
            total += w;
        }
        require(total > 0, "rarityWeights must not all be zero");

        require(leaderProfiles != null && leaderProfiles.keySet().equals(Set.copyOf(RARITIES)),
                "leaderProfiles must define exactly " + RARITIES);
        for (String r : RARITIES) {
            LeaderProfile p = leaderProfiles.get(r);
            require(p != null, "leaderProfiles." + r + " missing");
            range("leaderProfiles." + r + ".statMin", p.statMin(), 1, 1000);
            range("leaderProfiles." + r + ".statMax", p.statMax(), p.statMin(), 1000);
            require(Double.isFinite(p.growthMin()) && p.growthMin() >= 0 && p.growthMin() <= 100,
                    "leaderProfiles." + r + ".growthMin must be within 0..100");
            require(Double.isFinite(p.growthMax()) && p.growthMax() >= p.growthMin() && p.growthMax() <= 100,
                    "leaderProfiles." + r + ".growthMax must be within growthMin..100");
        }
    }

    private static Set<String> names(Enum<?>[] values) {
        Set<String> s = new HashSet<>();
        for (Enum<?> v : values) {
            s.add(v.name());
        }
        return s;
    }

    private static void cost(String name, Cost c) {
        require(c != null, name + " missing");
        amount(name + ".money", c.money());
        amount(name + ".wood", c.wood());
        amount(name + ".iron", c.iron());
        amount(name + ".food", c.food());
    }

    private static void amount(String name, long v) {
        range(name, v, 0, MAX_AMOUNT);
    }

    private static void rate(String name, double v) {
        require(Double.isFinite(v) && v >= 0 && v <= MAX_RATE, name + " must be a finite value within 0.." + MAX_RATE);
    }

    private static void range(String name, long v, long min, long max) {
        require(v >= min && v <= max, name + " must be within " + min + ".." + max + " (was " + v + ")");
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new IllegalStateException("Invalid balance: " + message);
        }
    }
}
