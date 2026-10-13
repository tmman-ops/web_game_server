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

    /** Bounded deterministic economy policy. It never assumes a queued build has already completed. */
    private Plan decide(Snapshot s) {
        List<Action> actions = new ArrayList<>();
        MeResponse state = s.privateState();
        long money = state.player().money();
        MeResponse.LandDto land = state.lands().getFirst();
        long wood = land.wood(), iron = land.iron(), food = land.food();
        if (s.privateState().leaders().isEmpty() && s.privateState().recruitAvailableAt() == null) {
            actions.add(new Action("RECRUIT", "Recruit the first leader.", Map.of("cityId", land.cityId())));
            money -= balances.current().recruitCost();
        }
        boolean[] occupied = new boolean[16];
        land.buildings().forEach(b -> occupied[b.slot()] = true);
        Set<Integer> pendingSlots = new HashSet<>();
        state.jobs().stream().filter(j -> "BUILD".equals(j.kind()) && land.id().equals(j.landId()))
                .forEach(j -> { occupied[j.slot()] = true; pendingSlots.add(j.slot()); });
        BuildingType[] priorities = {BuildingType.INFANTRY_BARRACKS, BuildingType.LUMBERYARD,
                BuildingType.IRON_MINE, BuildingType.FARM, BuildingType.MARKET};
        int typeIndex = 0;
        for (int slot = 0; slot < occupied.length && actions.size() < MAX_ACTIONS && typeIndex < priorities.length; slot++) {
            if (occupied[slot]) continue;
            BuildingType type = priorities[typeIndex++];
            Balance.Cost cost = balances.current().building(type).cost();
            if (money < cost.money() || wood < cost.wood() || iron < cost.iron() || food < cost.food()) continue;
            actions.add(new Action("BUILD", "Queue an affordable " + type + " on an empty slot.",
                    Map.of("landId", land.id(), "slot", slot, "type", type.name())));
            money -= cost.money(); wood -= cost.wood(); iron -= cost.iron(); food -= cost.food();
        }
        for (MeResponse.BuildingDto building : land.buildings()) {
            if (actions.size() >= MAX_ACTIONS) break;
            if (pendingSlots.contains(building.slot())) continue;
            BuildingType type = BuildingType.parse(building.type());
            if (type == null || building.level() >= balances.current().maxLevel(type)) continue;
            Balance.Cost cost = balances.current().building(type).cost().times(building.level() + 1L);
            if (money < cost.money() || wood < cost.wood() || iron < cost.iron() || food < cost.food()) continue;
            actions.add(new Action("BUILD", "Queue an affordable upgrade of the existing " + type + ".",
                    Map.of("landId", land.id(), "slot", building.slot(), "type", type.name())));
            money -= cost.money(); wood -= cost.wood(); iron -= cost.iron(); food -= cost.food();
        }
        // Training is only planned when the snapshot already contains a completed barracks.
        boolean infantryReady = land.buildings().stream().anyMatch(b -> "INFANTRY_BARRACKS".equals(b.type()) && b.level() >= 1);
        Balance.Cost unit = balances.current().unitCost(com.fourbanners.server.economy.UnitType.INFANTRY, 1);
        int count = 10;
        if (infantryReady && actions.size() < MAX_ACTIONS && wood >= unit.wood() * count
                && iron >= unit.iron() * count && food >= unit.food() * count) {
            actions.add(new Action("TRAIN", "Queue ten tier-1 infantry using an already completed barracks.",
                    Map.of("landId", land.id(), "type", "INFANTRY", "tier", 1, "count", count)));
        }
        List<Outcome> outcomes = new ArrayList<>();
        for (int i = 0; i < actions.size(); i++) outcomes.add(new Outcome(i, "PENDING", null, null));
        return new Plan(actions.isEmpty() ? "No affordable independent economy action is available."
                : "Execute independent economy actions in order.", List.copyOf(actions), outcomes);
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
            default -> throw new IllegalArgumentException("Unsupported AI action " + action.kind());
        }
    }

    static void validate(Plan plan) {
        if (plan == null || plan.actions() == null || plan.outcomes() == null || plan.actions().size() > MAX_ACTIONS
                || plan.outcomes().size() != plan.actions().size()) {
            throw new IllegalArgumentException("AI plan must contain at most " + MAX_ACTIONS + " actions and one outcome per action");
        }
        for (Action a : plan.actions()) {
            if (a == null || a.arguments() == null || !List.of("RECRUIT", "BUILD", "TRAIN").contains(a.kind()))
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
                default -> throw new IllegalArgumentException("Unsupported AI action");
            }
        }
    }

    private static String string(Map<String, Object> args, String key) {
        Object value = args.get(key);
        if (!(value instanceof String s) || s.isBlank()) throw new IllegalArgumentException("Missing string " + key);
        return s;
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
