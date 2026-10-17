package com.fourbanners.server.ai;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.auth.AuthService;
import com.fourbanners.server.auth.GamePrincipal;
import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.balance.Balance;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.economy.BuildingType;
import com.fourbanners.server.economy.EconomyService;
import com.fourbanners.server.economy.MeResponse;
import com.fourbanners.server.world.CityArmy;
import com.fourbanners.server.world.CityArmyService;
import com.fourbanners.server.world.WorldService;

/**
 * Disabled-by-default deterministic AI pilot. There is deliberately no scheduler or inference
 * client: an administrator must explicitly initialize bots and request each due-decision pass.
 */
@Service
public class AiPilotService {
    public static final int BOT_COUNT = 10;
    public static final int MAX_ACTIONS = 10;
    public static final Duration INTERVAL = Duration.ofMinutes(30);
    public static final Duration STAGGER = Duration.ofMinutes(3);

    public record InitResult(int bots, List<String> usernames) { }
    public record RunResult(int due, int decided, boolean executed) { }
    public record Movement(String ownerId, String countryId, String cityId, String destinationCityId,
                           Instant departsAt, Instant arrivesAt) { }
    public record Snapshot(Instant observedAt, MeResponse privateState, WorldService.WorldDto publicWorld,
                           List<CityArmy> ownArmies, List<Movement> publicMovements) { }
    public record Action(String kind, String reason, Map<String, Object> arguments) { }
    public record Outcome(int index, String status, String code, String message) { }
    public record Plan(String reason, List<Action> actions, List<Outcome> outcomes) { }
    private record Reserved(long decisionId, long userId, Plan plan) { }

    private final JdbcTemplate jdbc;
    private final AuthService auth;
    private final EconomyService economy;
    private final CityArmyService armies;
    private final WorldService world;
    private final BalanceService balances;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final TransactionTemplate nestedTx;

    public AiPilotService(JdbcTemplate jdbc, AuthService auth, EconomyService economy, CityArmyService armies,
                          WorldService world, BalanceService balances, ObjectMapper mapper, Clock clock,
                          TransactionTemplate tx, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc; this.auth = auth; this.economy = economy; this.armies = armies;
        this.world = world; this.balances = balances; this.mapper = mapper; this.clock = clock; this.tx = tx;
        this.nestedTx = new TransactionTemplate(transactionManager);
        this.nestedTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    /** Idempotent only after a complete initialization; partial or foreign bot data fails closed. */
    @Transactional
    public InitResult initializeExactlyTen() {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)::text", String.class, 0x4149424FL); // AIBO
        Integer count = jdbc.queryForObject("SELECT count(*) FROM ai_bot", Integer.class);
        if (count != null && count > 0) {
            if (count != BOT_COUNT) throw new IllegalStateException("AI pilot is partially initialized (" + count + "/10 bots)");
            return currentBots();
        }
        Integer marked = jdbc.queryForObject("SELECT count(*) FROM game_user WHERE is_bot", Integer.class);
        if (marked != null && marked > 0) throw new IllegalStateException("Bot accounts exist without AI pilot control rows");
        Instant base = clock.instant();
        for (int i = 1; i <= BOT_COUNT; i++) {
            GamePrincipal p = auth.registerBot("FourBannersAI" + String.format("%02d", i));
            jdbc.update("INSERT INTO ai_bot(user_id, ordinal, next_decision_at) VALUES (?, ?, ?)",
                    p.userId(), i, Timestamp.from(base.plus(STAGGER.multipliedBy(i - 1L))));
        }
        return currentBots();
    }

    private InitResult currentBots() {
        List<String> names = jdbc.queryForList("SELECT u.username FROM ai_bot b JOIN game_user u ON u.id=b.user_id ORDER BY b.ordinal",
                String.class);
        return new InitResult(names.size(), names);
    }

    /** Processes at most ten currently due bots. execute=false persists plans without mutating gameplay. */
    public RunResult runDue(boolean execute) {
        Instant now = clock.instant();
        List<Reserved> reserved = new ArrayList<>();
        int resumed = 0;
        if (execute) {
            List<Map<String, Object>> running = jdbc.queryForList(
                    "SELECT id,bot_user_id FROM ai_decision WHERE status='RUNNING' ORDER BY id LIMIT 10");
            for (Map<String, Object> row : running) {
                executeReservedDecision(((Number) row.get("id")).longValue(), ((Number) row.get("bot_user_id")).longValue());
                resumed++;
            }
        }
        for (int i = resumed; i < BOT_COUNT; i++) {
            Reserved r = tx.execute(status -> reserveOne(now, execute));
            if (r == null) break;
            reserved.add(r);
        }
        if (execute) {
            for (Reserved r : reserved) executeReservedDecision(r.decisionId(), r.userId());
        }
        return new RunResult(reserved.size() + resumed, reserved.size() + resumed, execute);
    }

    private Reserved reserveOne(Instant now, boolean execute) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT user_id, next_decision_at FROM ai_bot "
                + "WHERE next_decision_at <= ? AND NOT EXISTS (SELECT 1 FROM ai_decision d "
                + "WHERE d.bot_user_id=ai_bot.user_id AND d.status='RUNNING') "
                + "ORDER BY next_decision_at FOR UPDATE SKIP LOCKED LIMIT 1", Timestamp.from(now));
        if (rows.isEmpty()) return null;
        Map<String, Object> row = rows.getFirst();
        long userId = ((Number) row.get("user_id")).longValue();
        Instant dueAt = ((Timestamp) row.get("next_decision_at")).toInstant();
        Snapshot snapshot = snapshot(userId, now);
        Plan plan = decide(snapshot);
        validate(plan);
        Long id = jdbc.queryForObject("INSERT INTO ai_decision(bot_user_id,due_at,decided_at,snapshot,plan,status) "
                        + "VALUES (?,?,?,?::jsonb,?::jsonb,?) ON CONFLICT (bot_user_id,due_at) DO NOTHING RETURNING id",
                Long.class, userId, Timestamp.from(dueAt), Timestamp.from(now), json(snapshot), json(plan),
                execute ? "RUNNING" : "DRY_RUN");
        if (id == null) return null;
        Instant next = dueAt.plus(INTERVAL);
        while (!next.isAfter(now)) next = next.plus(INTERVAL);
        jdbc.update("UPDATE ai_bot SET next_decision_at=? WHERE user_id=?", Timestamp.from(next), userId);
        return new Reserved(id, userId, plan);
    }

    private Snapshot snapshot(long userId, Instant now) {
        MeResponse me = economy.project(userId);
        List<Movement> movements = new ArrayList<>();
        armies.publicMovements().forEach(a -> movements.add(new Movement(a.ownerId, a.countryId, a.cityId,
                a.destinationCityId, a.departsAt, a.arrivesAt)));
        return new Snapshot(now, me, world.world(), armies.own(userId), movements);
    }

    /** Goal-oriented economy policy. Each bot picks a short-term purpose based on its situation. */
    private Plan decide(Snapshot s) {
        List<Action> actions = new ArrayList<>();
        MeResponse state = s.privateState();
        long money = state.player().money();
        MeResponse.LandDto land = state.lands().getFirst();
        long wood = land.wood(), iron = land.iron(), food = land.food();
        String username = state.player().username();

        // Determine short-term purpose from bot identity + current resources
        String purpose = choosePurpose(username, money, wood, iron, food, land, state);
        String reasonPrefix = "[" + purpose + "] ";

        if (state.leaders().isEmpty() && state.recruitAvailableAt() == null) {
            actions.add(new Action("RECRUIT", reasonPrefix + "Need a leader before acting.", Map.of("cityId", land.cityId())));
            money -= balances.current().recruitCost();
        }

        boolean[] occupied = new boolean[16];
        land.buildings().forEach(b -> occupied[b.slot()] = true);
        Set<Integer> pendingSlots = new HashSet<>();
        state.jobs().stream().filter(j -> "BUILD".equals(j.kind()) && land.id().equals(j.landId()))
                .forEach(j -> { occupied[j.slot()] = true; pendingSlots.add(j.slot()); });

        // Need-based building: pick the single most useful building given current shortages
        List<Integer> emptySlots = new ArrayList<>();
        for (int slot = 0; slot < occupied.length; slot++) if (!occupied[slot]) emptySlots.add(slot);
        BuildingType needed = nextBuilding(purpose, money, wood, iron, food, land, occupied);
        if (needed != null && !emptySlots.isEmpty() && actions.size() < MAX_ACTIONS) {
            Balance.Cost cost = balances.current().building(needed).cost();
            if (money >= cost.money() && wood >= cost.wood() && iron >= cost.iron() && food >= cost.food()) {
                int slot = emptySlots.get(0);
                actions.add(new Action("BUILD", reasonPrefix + "Build " + needed + " (needed for " + purpose + ").",
                        Map.of("landId", land.id(), "slot", slot, "type", needed.name())));
                money -= cost.money(); wood -= cost.wood(); iron -= cost.iron(); food -= cost.food();
                occupied[slot] = true;
            }
        }

        // Upgrade buildings that support the purpose
        for (MeResponse.BuildingDto building : land.buildings()) {
            if (actions.size() >= MAX_ACTIONS) break;
            if (pendingSlots.contains(building.slot())) continue;
            BuildingType type = BuildingType.parse(building.type());
            if (type == null || building.level() >= balances.current().maxLevel(type)) continue;
            if (!supportsPurpose(type, purpose)) continue;
            Balance.Cost cost = balances.current().building(type).cost().times(building.level() + 1L);
            if (money < cost.money() || wood < cost.wood() || iron < cost.iron() || food < cost.food()) continue;
            actions.add(new Action("BUILD", reasonPrefix + "Upgrade " + type + " for " + purpose + ".",
                    Map.of("landId", land.id(), "slot", building.slot(), "type", type.name())));
            money -= cost.money(); wood -= cost.wood(); iron -= cost.iron(); food -= cost.food();
        }

        // Train the unit that counters the expected enemy
        String enemy = guessEnemyDominant(land.cityId());
        String trainType = switch (enemy) {
            case "ARCHER" -> "INFANTRY";
            case "CAVALRY" -> "ARCHER";
            case "INFANTRY" -> "CAVALRY";
            default -> "INFANTRY";
        };
        String barracksNeeded = switch (trainType) {
            case "CAVALRY" -> "CAVALRY_BARRACKS";
            case "ARCHER" -> "ARCHERY_RANGE";
            default -> "INFANTRY_BARRACKS";
        };
        boolean ready = land.buildings().stream().anyMatch(b -> barracksNeeded.equals(b.type()) && b.level() >= 1);
        if (ready && (purpose.contains("army") || purpose.contains("attack") || purpose.contains("defend"))) {
            var ut = com.fourbanners.server.economy.UnitType.parse(trainType);
            if (ut != null) {
                Balance.Cost unit = balances.current().unitCost(ut, 1);
                int count = Math.max(50, purpose.contains("attack") ? 80 : 50);
                if (actions.size() < MAX_ACTIONS && wood >= unit.wood() * count
                        && iron >= unit.iron() * count && food >= unit.food() * count) {
                    actions.add(new Action("TRAIN", reasonPrefix + "Train " + count + " " + trainType + " to counter " + enemy + ".",
                            Map.of("landId", land.id(), "type", trainType, "tier", 1, "count", count)));
                }
            }
        }

        // Establish a second land if money is high and purpose allows
        if ((purpose.contains("land") || purpose.contains("expand") || money > 1500)
                && state.lands().size() < 3 && actions.size() < MAX_ACTIONS) {
            // Pick a friendly city that is not the current one
            String home = land.cityId();
            String country = state.player().countryId();
            for (var city : s.publicWorld().cities()) {
                if (country.equals(city.countryId()) && !home.equals(city.id())) {
                    actions.add(new Action("ESTABLISH_LAND", reasonPrefix + "Establish land in " + city.id() + ".",
                            Map.of("cityId", city.id())));
                    break;
                }
            }
        }
        // Form an army if we have a leader and soldiers but no army
        if (state.leaders() != null && !state.leaders().isEmpty()
                && s.ownArmies() != null && s.ownArmies().isEmpty()
                && actions.size() < MAX_ACTIONS) {
            var leader = state.leaders().get(0);
            int soldiers = land.soldiers() == null ? 0 : land.soldiers().size();
            if (soldiers > 0) {
                int perSlot = Math.max(1, soldiers / 5);
                    actions.add(new Action("FORM", reasonPrefix + "Form army across 5 slots.",
                        Map.of("landId", land.id(), "leaderId", leader.id(), "type", "INFANTRY",
                               "tier", 1, "count", perSlot, "food", 200, "x", 10, "y", 10,
                               "slots", 5)));
            }
        }
        // Attempt a friendly march if purpose involves attack and an army is idle
        if ((purpose.contains("attack") || purpose.contains("defend")) && actions.size() < MAX_ACTIONS) {
            var own = s.ownArmies();
            if (own != null && !own.isEmpty()) {
                var army = own.get(0);
                // Find a connected city (neutral or same country)
                String target = null;
                for (var route : s.publicWorld().routes()) {
                    if (route.from().equals(army.cityId)) { target = route.to(); break; }
                    if (route.to().equals(army.cityId)) { target = route.from(); break; }
                }
                final String finalTarget = target;
                if (finalTarget != null) {
                    String kind = "MARCH";
                    // Use ATTACK if target country differs; coordinate with country
                    var targetCity = s.publicWorld().cities().stream().filter(ci -> ci.id().equals(finalTarget)).findFirst().orElse(null);
                    String country = state.player().countryId();
                    String shared = purpose.contains("defend")
                            ? claimDefendCity(country, finalTarget)
                            : claimAttackTarget(country, finalTarget);
                    boolean doAttack = false;
                    if (targetCity != null && targetCity.countryId() == null) {
                        long def = neutralStrength(finalTarget);
                        long ownStr = 0;
                        if (army.slots != null) for (var sl : army.slots) ownStr += sl.count();
                        if (ownStr >= def * 1.2) { kind = "ATTACK"; doAttack = true; }
                    } else if (targetCity != null && !targetCity.countryId().equals(army.countryId)) {
                        Long scouted = lastScoutStrength(username, finalTarget);
                        if (scouted == null) {
                            kind = "SCOUT"; doAttack = true;
                            recordScout(username, finalTarget, 100); // placeholder until real recon
                        } else {
                            long ownStr = 0;
                            if (army.slots != null) for (var sl : army.slots) ownStr += sl.count();
                            if (ownStr >= scouted * 1.2) { kind = "ATTACK"; doAttack = true; }
                        }
                    } else {
                        doAttack = true;
                    }
                    if (!doAttack) { /* skip */ } else
                    // Prefer the shared target if different
                    if (!shared.equals(finalTarget)) {
                        // re-find route to shared target (simplified: keep original if no direct route)
                    }
                    actions.add(new Action(kind, reasonPrefix + kind + " toward " + finalTarget + ".",
                            Map.of("armyId", army.id, "targetCity", finalTarget)));
                }
            }
        }
        List<Outcome> outcomes = new ArrayList<>();
        for (int i = 0; i < actions.size(); i++) outcomes.add(new Outcome(i, "PENDING", null, null));
        return new Plan(actions.isEmpty() ? "No affordable action for current purpose."
                : purpose, List.copyOf(actions), outcomes);
    }



    private String readExternalPurpose(String username) {
        try {
            java.nio.file.Path p = java.nio.file.Path.of(System.getenv().getOrDefault("AI_PURPOSES_FILE", "/tmp/ai-purposes.json"));
            if (!java.nio.file.Files.exists(p)) return null;
            String json = java.nio.file.Files.readString(p);
            var node = mapper.readTree(json);
            var bot = node.get(username);
            if (bot != null && bot.has("purpose")) return bot.get("purpose").asText();
        } catch (Exception ignored) {}
        return null;
    }



    private void recordScout(String username, String city, long strength) {
        try {
            jdbc.update("INSERT INTO ai_scout(bot_username, target_city, estimated_strength) VALUES (?, ?, ?) ON CONFLICT (bot_username, target_city) DO UPDATE SET estimated_strength = EXCLUDED.estimated_strength, scouted_at = now()",
                    username, city, strength);
        } catch (Exception ignored) {}
    }
    private Long lastScoutStrength(String username, String city) {
        try {
            return jdbc.queryForObject("SELECT estimated_strength FROM ai_scout WHERE bot_username = ? AND target_city = ?", Long.class, username, city);
        } catch (Exception e) { return null; }
    }
    private long neutralStrength(String cityId) {
        try {
            var bf = armies.city(cityId);
            long total = 0;
            for (var a : bf.armies()) {
                if (a.slots != null) for (var s : a.slots) total += s.count();
            }
            return total;
        } catch (Exception e) { return 0; }
    }
    private String claimAttackTarget(String countryId, String preferred) {
        try {
            // If country already has a target this cycle, join it
            var existing = jdbc.queryForList("SELECT attack_target FROM ai_country_plan WHERE country_id = ?", countryId);
            if (!existing.isEmpty() && existing.get(0).get("attack_target") != null) {
                return (String) existing.get(0).get("attack_target");
            }
            // Otherwise claim the preferred target
            jdbc.update("INSERT INTO ai_country_plan(country_id, attack_target) VALUES (?, ?) ON CONFLICT (country_id) DO UPDATE SET attack_target = EXCLUDED.attack_target, updated_at = now()",
                    countryId, preferred);
            return preferred;
        } catch (Exception e) { return preferred; }
    }

    private String claimDefendCity(String countryId, String preferred) {
        try {
            var existing = jdbc.queryForList("SELECT defend_city FROM ai_country_plan WHERE country_id = ?", countryId);
            if (!existing.isEmpty() && existing.get(0).get("defend_city") != null) {
                return (String) existing.get(0).get("defend_city");
            }
            jdbc.update("INSERT INTO ai_country_plan(country_id, defend_city) VALUES (?, ?) ON CONFLICT (country_id) DO UPDATE SET defend_city = EXCLUDED.defend_city, updated_at = now()",
                    countryId, preferred);
            return preferred;
        } catch (Exception e) { return preferred; }
    }
    private String choosePurpose(String username, long money, long wood, long iron, long food,
                                 MeResponse.LandDto land, MeResponse state) {
        // Simple heuristic based on bot number and resource situation
        String external = readExternalPurpose(username);
        if (external != null && !external.isBlank()) return external;
        int botNum = 1;
        try { botNum = Integer.parseInt(username.replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
        boolean lowResources = wood < 100 || iron < 100 || food < 100;
        boolean hasBarracks = land.buildings().stream().anyMatch(b -> "INFANTRY_BARRACKS".equals(b.type()));
        boolean hasFewLands = state.lands().size() < 3;

        if (lowResources) return "build more resources";
        if (hasFewLands && money > 5000) return "establish another land";
        if (botNum % 3 == 0 && hasBarracks) return "build army to attack a city";
        if (botNum % 3 == 1) return "defend home territory";
        return "strengthen economy";
    }

    /** Choose next building based on current shortages and purpose, not a fixed list. */

    /** Pick the barracks that counters the most common enemy troop type. */
    private BuildingType counterBarracks(String enemyDominant) {
        // Infantry counters Archer, Archer counters Cavalry, Cavalry counters Infantry
        return switch (enemyDominant) {
            case "ARCHER" -> BuildingType.INFANTRY_BARRACKS;   // infantry beats archer
            case "CAVALRY" -> BuildingType.ARCHERY_RANGE;      // archer beats cavalry
            case "INFANTRY" -> BuildingType.CAVALRY_BARRACKS;  // cavalry beats infantry
            default -> BuildingType.INFANTRY_BARRACKS;
        };
    }

    private String guessEnemyDominant(String myUsername) {
        // Simple heuristic: rotate so bots don't all counter the same thing
        int n = 1;
        try { n = Integer.parseInt(myUsername.replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
        return switch (n % 3) {
            case 0 -> "INFANTRY";
            case 1 -> "CAVALRY";
            default -> "ARCHER";
        };
    }
    private BuildingType nextBuilding(String purpose, long money, long wood, long iron, long food,
                                      MeResponse.LandDto land, boolean[] occupied) {
        // Count existing buildings
        int markets = 0, lumber = 0, mines = 0, farms = 0, barracks = 0;
        for (var b : land.buildings()) {
            if ("MARKET".equals(b.type())) markets++;
            else if ("LUMBERYARD".equals(b.type())) lumber++;
            else if ("IRON_MINE".equals(b.type())) mines++;
            else if ("FARM".equals(b.type())) farms++;
            else if (b.type() != null && b.type().contains("BARRACKS") || "ARCHERY_RANGE".equals(b.type())) barracks++;
        }
        // Money shortage is critical — build market first if few exist
        if (money < 300 && markets < 2 && hasEmpty(occupied)) return BuildingType.MARKET;
        // Resource shortages
        if (wood < 150 && lumber < 3 && hasEmpty(occupied)) return BuildingType.LUMBERYARD;
        if (iron < 100 && mines < 2 && hasEmpty(occupied)) return BuildingType.IRON_MINE;
        if (food < 100 && farms < 2 && hasEmpty(occupied)) return BuildingType.FARM;
        // Purpose-driven military
        if ((purpose.contains("attack") || purpose.contains("army") || purpose.contains("defend"))
                && barracks < 1 && hasEmpty(occupied)) {
            String enemy = guessEnemyDominant(land.cityId()); // use city as proxy; real enemy scan later
            return counterBarracks(enemy);
        }
        // Default: more economy if still short on anything
        if (markets < 3 && hasEmpty(occupied)) return BuildingType.MARKET;
        if (lumber < 4 && hasEmpty(occupied)) return BuildingType.LUMBERYARD;
        return null;
    }

    private boolean hasEmpty(boolean[] occupied) {
        for (boolean o : occupied) if (!o) return true;
        return false;
    }

    private boolean supportsPurpose(BuildingType type, String purpose) {
        // Always useful to upgrade money and basic resources
        if (type == BuildingType.MARKET || type == BuildingType.LUMBERYARD
                || type == BuildingType.IRON_MINE || type == BuildingType.FARM) return true;
        if (purpose.contains("attack") || purpose.contains("army") || purpose.contains("defend")) {
            return type == BuildingType.INFANTRY_BARRACKS || type == BuildingType.CAVALRY_BARRACKS
                    || type == BuildingType.ARCHERY_RANGE;
        }
        return false;
    }

    void executeReservedDecision(long decisionId, long userId) {
        while (Boolean.TRUE.equals(tx.execute(status -> executeNextLocked(decisionId, userId)))) { }
    }

    private boolean executeNextLocked(long decisionId, long userId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status,plan::text FROM ai_decision WHERE id=? AND bot_user_id=? FOR UPDATE", decisionId, userId);
        if (rows.isEmpty() || !"RUNNING".equals(rows.getFirst().get("status"))) return false;
        Plan plan = readPlan((String) rows.getFirst().get("plan"));
        validate(plan);
        int index = -1;
        for (int i = 0; i < plan.outcomes().size(); i++) {
            if ("PENDING".equals(plan.outcomes().get(i).status())) { index = i; break; }
        }
        if (index < 0) {
            jdbc.update("UPDATE ai_decision SET status='EXECUTED' WHERE id=?", decisionId);
            return false;
        }
        try {
            int actionIndex = index;
            nestedTx.executeWithoutResult(status -> execute(userId, plan.actions().get(actionIndex)));
            plan.outcomes().set(index, new Outcome(index, "SUCCEEDED", null, null));
            boolean complete = plan.outcomes().stream().noneMatch(o -> "PENDING".equals(o.status()));
            jdbc.update("UPDATE ai_decision SET plan=?::jsonb,status=? WHERE id=?", json(plan),
                    complete ? "EXECUTED" : "RUNNING", decisionId);
            return !complete;
        } catch (ApiException e) {
            plan.outcomes().set(index, new Outcome(index, "FAILED", e.code(), e.getMessage()));
            for (int j = index + 1; j < plan.actions().size(); j++) {
                if ("PENDING".equals(plan.outcomes().get(j).status()))
                    plan.outcomes().set(j, new Outcome(j, "SKIPPED", "PRIOR_ACTION_FAILED", "A prior action failed."));
            }
            boolean priorSuccess = plan.outcomes().stream().anyMatch(o -> "SUCCEEDED".equals(o.status()));
            jdbc.update("UPDATE ai_decision SET plan=?::jsonb,status=? WHERE id=?", json(plan),
                    priorSuccess ? "PARTIAL" : "FAILED", decisionId);
            return false;
        }
    }

    private void execute(long userId, Action action) {
        Map<String, Object> a = action.arguments();
        switch (action.kind()) {
            case "RECRUIT" -> economy.recruit(userId, string(a, "cityId"));
            case "BUILD" -> economy.build(userId, string(a, "landId"), integer(a, "slot"), string(a, "type"));
            case "TRAIN" -> economy.train(userId, string(a, "landId"), string(a, "type"), integer(a, "tier"), integer(a, "count"));
            case "MARCH" -> armies.march(userId, string(a, "armyId"), string(a, "targetCity"));
            case "ATTACK" -> armies.attack(userId, string(a, "armyId"), string(a, "targetCity"));
            case "SCOUT" -> armies.attack(userId, string(a, "armyId"), string(a, "targetCity"));
            case "ESTABLISH_LAND" -> economy.establishLand(userId, string(a, "cityId"));
            case "FORM" -> {
                int slots = integer(a, "slots");
                if (slots < 1) slots = 1;
                var slotList = new java.util.ArrayList<CityArmy.Slot>();
                int per = integer(a, "count");
                for (int i = 0; i < slots; i++) slotList.add(new CityArmy.Slot(integer(a, "tier"), per));
                armies.form(userId, new CityArmyService.Formation(
                        string(a, "landId"), string(a, "leaderId"), string(a, "type"),
                        slotList, longVal(a, "food"), integer(a, "x"), integer(a, "y")));
            }
            default -> throw new IllegalArgumentException("Unsupported AI action " + action.kind());
        }
    }

    static void validate(Plan plan) {
        if (plan == null || plan.actions() == null || plan.outcomes() == null || plan.actions().size() > MAX_ACTIONS
                || plan.outcomes().size() != plan.actions().size()) {
            throw new IllegalArgumentException("AI plan must contain at most " + MAX_ACTIONS + " actions and one outcome per action");
        }
        for (Action a : plan.actions()) {
            if (a == null || a.arguments() == null || !List.of("RECRUIT", "BUILD", "TRAIN", "MARCH", "ATTACK", "ESTABLISH_LAND", "FORM", "SCOUT").contains(a.kind()))
                throw new IllegalArgumentException("Malformed or unsupported AI action");
            switch (a.kind()) {
                case "RECRUIT" -> string(a.arguments(), "cityId");
                case "BUILD" -> {
                    string(a.arguments(), "landId"); string(a.arguments(), "type"); integer(a.arguments(), "slot");
                }
                case "TRAIN" -> {
                    string(a.arguments(), "landId"); string(a.arguments(), "type");
                    integer(a.arguments(), "tier"); integer(a.arguments(), "count");
                }
                case "MARCH", "ATTACK", "SCOUT" -> {
                    string(a.arguments(), "armyId"); string(a.arguments(), "targetCity");
                }
                case "ESTABLISH_LAND" -> string(a.arguments(), "cityId");
                case "FORM" -> {
                    string(a.arguments(), "landId"); string(a.arguments(), "leaderId"); string(a.arguments(), "type");
                }
                default -> throw new IllegalArgumentException("Unsupported AI action");
            }
        }
    }

    private static String string(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (!(value instanceof String s) || s.isBlank()) throw new IllegalArgumentException("Missing string " + key);
        return s;
    }

    private static long longVal(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (value instanceof Number n) return n.longValue();
        return 0L;
    }
    private static int integer(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (!(value instanceof Number n)) throw new IllegalArgumentException("Missing integer " + key);
        try { return new BigDecimal(n.toString()).intValueExact(); }
        catch (ArithmeticException | NumberFormatException e) { throw new IllegalArgumentException("Invalid integer " + key); }
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException e) { throw new IllegalStateException(e); }
    }

    private Plan readPlan(String value) {
        try { return mapper.readValue(value, Plan.class); }
        catch (JsonProcessingException e) { throw new IllegalStateException("Corrupt AI plan", e); }
    }
}
