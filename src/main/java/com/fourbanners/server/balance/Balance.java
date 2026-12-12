package com.fourbanners.server.balance;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.fourbanners.server.economy.BuildingType;
import com.fourbanners.server.economy.UnitType;

/**
 * Live economy balance. The effective copy lives in {@code balance_state} (PostgreSQL) and is
 * changed by admin publication or an explicitly changed {@code GAME_BALANCE_PATH} file; every
 * numeric value must be present, finite, non-negative and bounded.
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
        LandDefaults landDefaults,
        InventionDef invention,
        Map<String, Double> rarityWeights,
        Map<String, LeaderProfile> leaderProfiles,
        Rules rules,
        Combat combat) {
    public static final int SLOTS = 20;
    public static final int TIERS = 4;
    public static final List<String> RARITIES = List.of("S", "A", "B", "C", "D", "E");

    static final long MAX_AMOUNT = 1_000_000_000L;
    static final double MAX_RATE = 1_000_000d;
    static final double MAX_MULTIPLIER = 100d;
    static final double MAX_FEE_RATE = 1000d;
    static final int MAX_LEVEL_LIMIT = 100;

    public record Cost(long money, long wood, long iron, long food) {
        public Cost times(long factor) {
            return new Cost(money * factor, wood * factor, iron * factor, food * factor);
        }
    }

    public record BuildingDef(double baseProductionPerHour, Cost cost) {
    }

    /** Fractional per-soldier prices; charge whole resources once for the complete batch. */
    public record UnitCost(double money, double wood, double iron, double food) {
        public Cost times(long count) {
            return new Cost(total(money,count),total(wood,count),total(iron,count),total(food,count));
        }
        private static long total(double price,long count) {
            return java.math.BigDecimal.valueOf(price).multiply(java.math.BigDecimal.valueOf(count))
                    .setScale(0,java.math.RoundingMode.CEILING).longValueExact();
        }
    }

    public record UnitDef(List<UnitCost> tiers) {
    }

    public record StarterBuilding(int slot, String type, int level) {
    }

    public record Starter(long money, long wood, long iron, long food, List<StarterBuilding> buildings) {
    }

    /** Every new land starts with these stockpiles and buildings, in addition to anything the player builds. */
    public record LandDefaults(long wood, long iron, long food, List<StarterBuilding> buildings) {
    }

    /** Inventing one soldier tier: paid up front, completes after {@code seconds / technology level}. */
    public record InventionTier(Cost cost, long seconds) {
    }

    public record InventionDef(List<InventionTier> tiers) {
        public InventionTier tier(int tier) {
            return tiers.get(tier - 1);
        }
    }

    public record LeaderProfile(int statMin, int statMax, double growthMin, double growthMax) {
    }

    /**
     * Timing, level and multiplier rules. {@code productionMultiplier} scales every building's
     * {@code baseProductionPerHour}; production buildings (those with a resource) cap at
     * {@code resourceMaxLevel}, barracks (military buildings) at {@code militaryMaxLevel}, all
     * others at {@code otherMaxLevel}. Training time is
     * {@code trainingSecondsPerSoldier x count x trainingTimeFactorByTier[tier-1] / barracks level}.
     */
    public record Rules(
            double productionMultiplier,
            int resourceMaxLevel,
            int militaryMaxLevel,
            int otherMaxLevel,
            long buildingSecondsPerLevel,
            long trainingSecondsPerSoldier,
            List<Long> trainingTimeFactorByTier,
            long transferSecondsPerRoute,
            double transferMoneyPerResource,
            Map<String, Integer> travelSecondsPerRoute) {

        public static Rules defaults() {
            return new Rules(2, 10, 10, 4, 60, 5, List.of(1L, 2L, 2L, 4L), 60, 0.1, travel());
        }

        /**
         * Rules implied by a balance stored before rules existed: single production rate.
         * Used only to settle elapsed time before upgrading to {@link #defaults()}.
         */
        public static Rules legacy() {
            return new Rules(1, 4, 10, 4, 60, 2, List.of(1L, 2L, 2L, 4L), 60, 0.1, travel());
        }

        private static Map<String, Integer> travel() {
            Map<String, Integer> m = new LinkedHashMap<>();
            m.put("INFANTRY", 120);
            m.put("CAVALRY", 60);
            m.put("ARCHER", 120);
            return m;
        }
    }

    public record Combat(List<Double> tierAttack, List<Double> tierHp,
                         Map<String, Integer> movement, Map<String, Integer> range) {
        public com.fourbanners.server.battle.BattleEngine.Settings settings() {
            var s = new com.fourbanners.server.battle.BattleEngine.Settings();
            s.tierAttack = tierAttack.stream().mapToDouble(Double::doubleValue).toArray();
            s.tierHp = tierHp.stream().mapToDouble(Double::doubleValue).toArray();
            s.movement = Map.copyOf(movement);
            s.range = Map.copyOf(range);
            return s;
        }
    }

    public Balance withRules(Rules r) {
        return new Balance(landCost, maxLands, maxLeaders, recruitCost, recruitCooldownSeconds, baseCapacity,
                warehouseCapacityPerLevel, dailyMoneyByLevel, buildings, units, starter, landDefaults, invention,
                rarityWeights, leaderProfiles, r, combat);
    }

    /** Maximum level: production buildings use {@code rules.resourceMaxLevel}, barracks {@code rules.militaryMaxLevel}, others {@code rules.otherMaxLevel}. */
    public int maxLevel(BuildingType type) {
        if (type.resource() != null) {
            return rules.resourceMaxLevel();
        }
        return type.military() ? rules.militaryMaxLevel() : rules.otherMaxLevel();
    }

    /** Training-time multiplier for a tier (tier 1 is the baseline). */
    public long trainingTimeFactor(int tier) {
        return rules.trainingTimeFactorByTier().get(tier - 1);
    }

    /** Displayed/effective per-level hourly production including the production multiplier. */
    public double effectiveProductionPerHour(BuildingType type) {
        return building(type).baseProductionPerHour() * rules.productionMultiplier();
    }

    public BuildingDef building(BuildingType type) {
        return buildings.get(type.name());
    }

    public UnitCost unitCost(UnitType type, int tier) {
        return units.get(type.name()).tiers().get(tier - 1);
    }

    public long dailyMoney(int level) {
        int idx = Math.min(Math.max(level, 1), dailyMoneyByLevel.size()) - 1;
        long increment=dailyMoneyByLevel.size()==1?100:Math.max(0,dailyMoneyByLevel.getLast()-dailyMoneyByLevel.get(dailyMoneyByLevel.size()-2));
        return dailyMoneyByLevel.get(idx)+Math.max(0L,(long)level-dailyMoneyByLevel.size())*increment;
    }

    /** Throws {@link IllegalStateException} describing the first invalid value. */
    public void validate() {
        require(combat != null && combat.tierAttack() != null && combat.tierHp() != null
                && combat.tierAttack().size() == TIERS && combat.tierHp().size() == TIERS,
                "combat must define attack and health for four tiers");
        for (int i = 0; i < TIERS; i++) {
            Double attack = combat.tierAttack().get(i), hp = combat.tierHp().get(i);
            require(attack != null && Double.isFinite(attack) && attack >= 0 && attack <= 10000, "combat attack must be within 0..10000");
            require(hp != null && Double.isFinite(hp) && hp >= .01 && hp <= 10000, "combat health must be within 0.01..10000");
        }
        require(combat.movement() != null && combat.range() != null
                && combat.movement().keySet().equals(names(UnitType.values()))
                && combat.range().keySet().equals(names(UnitType.values())), "combat must define movement and range for each soldier type");
        for (UnitType type : UnitType.values()) {
            require(combat.movement().get(type.name()) != null && combat.range().get(type.name()) != null, "combat movement and range missing");
            range("combat.movement", combat.movement().get(type.name()), 0, 20);
            range("combat.range", combat.range().get(type.name()), 1, 20);
        }
        require(rules != null, "rules missing");
        require(Double.isFinite(rules.productionMultiplier()) && rules.productionMultiplier() >= 0
                && rules.productionMultiplier() <= MAX_MULTIPLIER, "rules.productionMultiplier must be a finite value within 0.." + MAX_MULTIPLIER);
        range("rules.resourceMaxLevel", rules.resourceMaxLevel(), 1, MAX_LEVEL_LIMIT);
        range("rules.militaryMaxLevel", rules.militaryMaxLevel(), 10, 10);
        range("rules.otherMaxLevel", rules.otherMaxLevel(), 1, MAX_LEVEL_LIMIT);
        range("rules.buildingSecondsPerLevel", rules.buildingSecondsPerLevel(), 0, 30L * 24 * 3600);
        range("rules.trainingSecondsPerSoldier", rules.trainingSecondsPerSoldier(), 0, 24L * 3600);
        require(rules.trainingTimeFactorByTier() != null && rules.trainingTimeFactorByTier().size() == TIERS,
                "rules.trainingTimeFactorByTier must contain exactly " + TIERS + " entries");
        for (int i = 0; i < TIERS; i++) {
            Long f = rules.trainingTimeFactorByTier().get(i);
            require(f != null, "rules.trainingTimeFactorByTier[" + i + "] is null");
            range("rules.trainingTimeFactorByTier[" + i + "]", f, 0, 1000);
        }
        range("rules.transferSecondsPerRoute", rules.transferSecondsPerRoute(), 0, 7L * 24 * 3600);
        require(Double.isFinite(rules.transferMoneyPerResource()) && rules.transferMoneyPerResource() >= 0
                && rules.transferMoneyPerResource() <= MAX_FEE_RATE, "rules.transferMoneyPerResource must be a finite value within 0.." + MAX_FEE_RATE);
        require(rules.travelSecondsPerRoute() != null && rules.travelSecondsPerRoute().keySet().equals(names(UnitType.values())),
                "rules.travelSecondsPerRoute must define exactly " + names(UnitType.values()));
        for (UnitType t : UnitType.values()) {
            Integer v = rules.travelSecondsPerRoute().get(t.name());
            require(v != null, "rules.travelSecondsPerRoute." + t + " missing");
            range("rules.travelSecondsPerRoute." + t, v, 0, 7L * 24 * 3600);
        }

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
        checkNamedBuildings("starter", starter.buildings());

        require(landDefaults != null, "landDefaults missing");
        amount("landDefaults.wood", landDefaults.wood());
        amount("landDefaults.iron", landDefaults.iron());
        amount("landDefaults.food", landDefaults.food());
        checkNamedBuildings("landDefaults", landDefaults.buildings());
        Set<Integer> defaultSlots = new HashSet<>();
        for (StarterBuilding building : landDefaults.buildings()) defaultSlots.add(building.slot());
        for (StarterBuilding building : starter.buildings()) {
            require(!defaultSlots.contains(building.slot()), "starter and landDefaults share slot " + building.slot());
        }

        require(invention != null, "invention missing");
        require(invention.tiers() != null && invention.tiers().size() == TIERS,
                "invention.tiers must contain exactly " + TIERS + " entries");
        for (int i = 0; i < TIERS; i++) {
            InventionTier t = invention.tiers().get(i);
            require(t != null, "invention.tiers[" + i + "] is null");
            cost("invention.tiers[" + i + "].cost", t.cost());
            range("invention.tiers[" + i + "].seconds", t.seconds(), 0, 30L * 24 * 3600);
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

    private static void cost(String name, UnitCost c) {
        require(c != null, name + " missing");
        for(double value:new double[]{c.money(),c.wood(),c.iron(),c.food()})
            require(Double.isFinite(value) && value>=0 && value<=MAX_AMOUNT,name+" must contain finite costs within 0.."+MAX_AMOUNT);
    }

    /** Validates a named list of starting buildings (unique slots within the land's grid). */
    private void checkNamedBuildings(String prefix, List<StarterBuilding> list) {
        require(list != null && list.size() <= SLOTS, prefix + ".buildings invalid");
        Set<Integer> slots = new HashSet<>();
        for (StarterBuilding b : list) {
            require(b != null, prefix + ".buildings contains null");
            range(prefix + ".buildings.slot", b.slot(), 0, SLOTS - 1);
            require(slots.add(b.slot()), prefix + ".buildings slot " + b.slot() + " used twice");
            BuildingType type = BuildingType.parse(b.type());
            require(type != null, prefix + ".buildings type " + b.type() + " unknown");
            range(prefix + ".buildings.level", b.level(), 1, maxLevel(type));
        }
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
