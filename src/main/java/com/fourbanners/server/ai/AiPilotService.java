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
 * Deterministic AI pilot. An administrator must initialize bots before the scheduler can act.
 * No inference client or paid model calls are used.
 */
@Service
public class AiPilotService {
    public static final int BOT_COUNT = 10;
    public static final int RUN_BATCH_SIZE = 30;
    public static final int MAX_ACTIONS = 80;
    public static final Duration INTERVAL = Duration.ofMinutes(30);
    public static final Duration STAGGER = Duration.ofSeconds(179);
    public static final Duration DECISION_RETENTION = Duration.ofDays(3);

    public record InitResult(int bots, List<String> usernames) { }
    public record RunResult(int due, int decided, boolean executed) { }
    public record Movement(String ownerId, String countryId, String cityId, String destinationCityId,
                           Instant departsAt, Instant arrivesAt) { }
    public record Snapshot(Instant observedAt, MeResponse privateState, WorldService.WorldDto publicWorld,
                           List<CityArmy> ownArmies, List<Movement> publicMovements, Long allianceId,
                           com.fourbanners.server.alliance.AllianceService.Order objective, String enemyType) { }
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
    private final java.util.concurrent.ExecutorService workers;
    private final com.fourbanners.server.alliance.AllianceService alliances;
    private final com.fourbanners.server.world.CityDefenseService defenses;
    private final com.fourbanners.server.world.CountryRelationService relations;

    public AiPilotService(JdbcTemplate jdbc, AuthService auth, EconomyService economy, CityArmyService armies,
                          WorldService world, BalanceService balances, ObjectMapper mapper, Clock clock,
                          TransactionTemplate tx, PlatformTransactionManager transactionManager,
                          com.fourbanners.server.alliance.AllianceService alliances,
                          @org.springframework.beans.factory.annotation.Qualifier("aiWorkers") java.util.concurrent.ExecutorService workers,
                          com.fourbanners.server.world.CityDefenseService defenses,
                          com.fourbanners.server.world.CountryRelationService relations) {
        this.defenses=defenses;
        this.relations=relations;
        this.workers=workers;
        this.alliances=alliances;
        this.jdbc = jdbc; this.auth = auth; this.economy = economy; this.armies = armies;
        this.world = world; this.balances = balances; this.mapper = mapper; this.clock = clock;
        this.tx = new TransactionTemplate(transactionManager);this.tx.setTimeout(5);
        this.nestedTx = new TransactionTemplate(transactionManager);
        this.nestedTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
    }

    /** Retained for the original ten-player pilot and its fixtures. */
    @Transactional
    public InitResult initializeExactlyTen() {
        return initializePopulation(10);
    }

    /** Grow the managed population without replacing existing players or their deadlines. */
    @Transactional
    public InitResult initializePopulation(int targetCount) {
        return initializePopulation(targetCount, null);
    }

    @Transactional
    public InitResult initializePopulation(int targetCount, String countryId) {
        if(targetCount<1 || targetCount>1000)throw ApiException.badRequest("INVALID_POPULATION","Choose a total population from 1 to 1000.");
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)::text", String.class, 0x4149424FL); // AIBO
        Integer count = jdbc.queryForObject("SELECT count(*) FROM ai_bot", Integer.class);
        Integer marked = jdbc.queryForObject("SELECT count(*) FROM game_user WHERE is_bot", Integer.class);
        if (!marked.equals(count)) throw new IllegalStateException("Bot accounts exist without AI pilot control rows");
        if(count>=targetCount)return currentBots();
        if(targetCount-count>50)throw ApiException.badRequest("BATCH_TOO_LARGE","Add at most 50 AI players per request.");
        Instant base = clock.instant();
        long cycleSeconds = INTERVAL.toSeconds();
        for (int i = count+1; i <= targetCount; i++) {
            GamePrincipal p = auth.registerBot("FourBannersAI" + String.format("%02d", i), countryId);
            // Spread up to 1,000 bots evenly across the 30-minute window using a coprime stride (gcd(179, 1800) = 1).
            long offsetSeconds = Math.floorMod((i - 1L) * STAGGER.toSeconds(), cycleSeconds);
            jdbc.update("INSERT INTO ai_bot(user_id, ordinal, next_decision_at) VALUES (?, ?, ?)",
                    p.userId(), i, Timestamp.from(base.plusSeconds(offsetSeconds)));
            jdbc.update("UPDATE game_user SET username=(SELECT ai_chinese_name(country_id,?) FROM player_state WHERE user_id=?) WHERE id=?",i,p.userId(),p.userId());
        }
        return currentBots();
    }

    private InitResult currentBots() {
        List<String> names = jdbc.queryForList("SELECT u.username FROM ai_bot b JOIN game_user u ON u.id=b.user_id ORDER BY b.ordinal",
                String.class);
        return new InitResult(names.size(), names);
    }

    /** Remove completed or dry-run AI decisions older than the retention window while preserving RUNNING rows. */
    public int cleanupOldDecisions() {
        Instant cutoff = clock.instant().minus(DECISION_RETENTION);
        Integer deleted = tx.execute(status -> {
            jdbc.execute("SET LOCAL lock_timeout = '500ms'");
            return jdbc.update("DELETE FROM ai_decision WHERE decided_at < ? AND status <> 'RUNNING'",
                    Timestamp.from(cutoff));
        });
        return deleted == null ? 0 : deleted;
    }

    /** Resume pending work plus up to RUN_BATCH_SIZE new due decisions; retries must not starve other players. */
    public RunResult runDue(boolean execute) {
        Instant now = clock.instant();
        List<Reserved> reserved = new ArrayList<>();
        List<java.util.concurrent.CompletableFuture<Void>> work = new ArrayList<>();
        int resumed = 0;
        if (execute) {
            List<Map<String, Object>> running = jdbc.queryForList(
                    "SELECT id,bot_user_id FROM ai_decision WHERE status='RUNNING' ORDER BY id LIMIT ?", RUN_BATCH_SIZE);
            for (Map<String, Object> row : running) {
                work.add(java.util.concurrent.CompletableFuture.runAsync(()->executeReservedDecision(((Number) row.get("id")).longValue(), ((Number) row.get("bot_user_id")).longValue()),workers));
                resumed++;
            }
        }
        boolean anyDue = Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM ai_bot WHERE next_decision_at <= ? "
                        + "AND NOT EXISTS (SELECT 1 FROM ai_decision d WHERE d.bot_user_id=ai_bot.user_id AND d.status='RUNNING'))",
                Boolean.class, Timestamp.from(now)));
        if (anyDue) {
            WorldService.WorldDto publicWorld = world.world();
            List<Movement> publicMovements = new ArrayList<>();
            armies.publicMovements().forEach(a -> publicMovements.add(new Movement(a.ownerId, a.countryId, a.cityId,
                    a.destinationCityId, a.departsAt, a.arrivesAt)));
            List<Movement> sharedMovements = List.copyOf(publicMovements);
            for (int i = 0; i < RUN_BATCH_SIZE; i++) {
                Reserved r = tx.execute(status -> {
                    jdbc.execute("SET LOCAL lock_timeout = '500ms'");
                    return reserveOne(now, execute, publicWorld, sharedMovements);
                });
                if (r == null) break;
                reserved.add(r);
                if (execute && !r.plan().actions().isEmpty()) {
                    work.add(java.util.concurrent.CompletableFuture.runAsync(() -> executeReservedDecision(r.decisionId(), r.userId()), workers));
                }
            }
        }
        if (execute && !work.isEmpty()) {
            java.util.concurrent.CompletableFuture.allOf(work.toArray(java.util.concurrent.CompletableFuture[]::new)).join();
        }
        return new RunResult(reserved.size() + resumed, reserved.size() + resumed, execute);
    }

    private Reserved reserveOne(Instant now, boolean execute, WorldService.WorldDto publicWorld, List<Movement> sharedMovements) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT user_id, next_decision_at, next_land_index, personality FROM ai_bot "
                + "WHERE next_decision_at <= ? AND NOT EXISTS (SELECT 1 FROM ai_decision d "
                + "WHERE d.bot_user_id=ai_bot.user_id AND d.status='RUNNING') "
                + "ORDER BY next_decision_at FOR UPDATE SKIP LOCKED LIMIT 1", Timestamp.from(now));
        if (rows.isEmpty()) return null;
        Map<String, Object> row = rows.getFirst();
        long userId = ((Number) row.get("user_id")).longValue();
        Instant dueAt = ((Timestamp) row.get("next_decision_at")).toInstant();
        Snapshot snapshot = snapshot(userId, now, publicWorld, sharedMovements);
        int landIndex = ((Number) row.get("next_land_index")).intValue();
        var personality = AiPersonality.valueOf((String) row.get("personality"));
        Plan plan = decide(snapshot, landIndex, personality);
        validate(plan);
        String initialStatus = !execute ? "DRY_RUN" : plan.actions().isEmpty() ? "EXECUTED" : "RUNNING";
        Long id = jdbc.queryForObject("INSERT INTO ai_decision(bot_user_id,due_at,decided_at,snapshot,plan,status) "
                        + "VALUES (?,?,?,?::jsonb,?::jsonb,?) ON CONFLICT (bot_user_id,due_at) DO NOTHING RETURNING id",
                Long.class, userId, Timestamp.from(dueAt), Timestamp.from(now), json(snapshot), json(plan), initialStatus);
        if (id == null) return null;
        Instant next = dueAt.plus(INTERVAL);
        while (!next.isAfter(now)) next = next.plus(INTERVAL);
        int nextLandIndex = execute && !snapshot.privateState().lands().isEmpty()
                ? (landIndex % snapshot.privateState().lands().size() + 1) % snapshot.privateState().lands().size()
                : landIndex;
        jdbc.update("UPDATE ai_bot SET next_decision_at=?, next_land_index=? WHERE user_id=?",
                Timestamp.from(next), nextLandIndex, userId);
        return new Reserved(id, userId, plan);
    }

    private Snapshot snapshot(long userId, Instant now, WorldService.WorldDto publicWorld, List<Movement> movements) {
        MeResponse me = economy.project(userId);
        Long group=alliances.membership(userId);
        var order=group==null?null:alliances.latest(group);
        if(order!=null && !order.status().equals("ACTIVE"))order=null;
        String enemy=order==null?"":armies.visibleAt(order.cityId()).stream().filter(a->!me.player().countryId().equals(a.countryId))
                .max(java.util.Comparator.comparingLong(a->a.slots.stream().mapToLong(CityArmy.Slot::count).sum())).map(a->a.type).orElse("");
        return new Snapshot(now, me, publicWorld, armies.projectedOwn(userId), movements,group,order,enemy);
    }

    /** Goal-oriented economy policy. Evaluates all owned lands in rotated priority order each turn. */
    private Plan decide(Snapshot s, int landIndex, AiPersonality personality) {
        List<Action> actions = new ArrayList<>();
        MeResponse state = s.privateState();
        if (state.lands().isEmpty()) return new Plan("No surviving land; awaiting resettlement.", List.of(), new ArrayList<>());
        long money = state.player().money();
        boolean recruited = false;
        boolean establishedLand = false;
        String abandonedLandId = null;
        Set<String> assignedLeaders = new HashSet<>();
        if(state.leaders().size()>=balances.current().maxLeaders() && state.recruitAvailableAt()==null
                && money>=balances.current().recruitCost()*3 && actions.size() + 2 <= MAX_ACTIONS) {
            var replace=state.leaders().stream().filter(l->List.of("C","D","E").contains(l.rarity())
                    && s.ownArmies().stream().noneMatch(a->l.id().equals(a.leaderId)))
                    .min(java.util.Comparator.comparingInt(l->l.attack()+l.speed()+l.leadership())).orElse(null);
            var safe=s.publicWorld().cities().stream().filter(c->state.player().countryId().equals(c.countryId())&&!c.battleActive()).findFirst().orElse(null);
            if(replace!=null&&safe!=null) {
                actions.add(new Action("DISMISS_LEADER","Free a leader slot.",Map.of("leaderId",replace.id())));
                actions.add(new Action("RECRUIT","Recruit a replacement.",Map.of("cityId",safe.id())));
                money -= balances.current().recruitCost();
                recruited = true;
                assignedLeaders.add(replace.id());
            }
        }
        if(state.lands().size()>=balances.current().maxLands()&&money>=balances.current().landCost()*2 && actions.size() + 2 <= MAX_ACTIONS) {
            var target=s.publicWorld().cities().stream().filter(c->state.player().countryId().equals(c.countryId())&&!c.battleActive()
                    &&state.lands().stream().noneMatch(l->l.cityId().equals(c.id())))
                    .max(java.util.Comparator.comparingDouble(WorldService.CityDto::multiplier)).orElse(null);
            if(target!=null) {
                var replace=state.lands().stream().filter(l->l.soldiers().stream().noneMatch(t->t.count()>0)
                        &&state.jobs().stream().noneMatch(j->l.id().equals(j.landId())||l.id().equals(j.targetLandId()))
                        &&s.ownArmies().stream().noneMatch(a->l.cityId().equals(a.cityId))
                        &&s.publicWorld().cities().stream().anyMatch(c->c.id().equals(l.cityId())&&!c.battleActive()&&c.multiplier()<target.multiplier()))
                        .min(java.util.Comparator.comparingDouble(l->s.publicWorld().cities().stream().filter(c->c.id().equals(l.cityId())).findFirst().orElseThrow().multiplier())).orElse(null);
                if(replace!=null) {
                    actions.add(new Action("ABANDON_LAND","Free land quota for a higher-production city.",Map.of("landId",replace.id())));
                    actions.add(new Action("ESTABLISH_LAND","Establish higher-production land.",Map.of("cityId",target.id())));
                    money -= balances.current().landCost();
                    abandonedLandId = replace.id();
                    establishedLand = true;
                }
            }
        }

        String username = state.player().username();

        // Reserve deployment actions before spending the action budget on economy work.
        Set<String> committed=new HashSet<>(jdbc.queryForList("SELECT a.army_id::text FROM alliance_assignment a JOIN alliance_order o ON o.id=a.order_id WHERE a.user_id=? AND a.status IN ('PLANNED','MOVING','ARRIVED') AND o.status='ACTIVE' AND o.expires_at>?",
                String.class,Long.valueOf(state.player().id()),Timestamp.from(s.observedAt())));
        List<CityArmy> candidates = new ArrayList<>(s.ownArmies().stream().filter(a->!committed.contains(a.id)).toList());
        java.util.Collections.shuffle(candidates, new Random(username.hashCode() ^ s.observedAt().toEpochMilli()));
        int deploying = (int)candidates.stream().filter(a -> a.destinationCityId != null).count();
        int quota = (candidates.size() + 1) / 2;
        int participants = s.objective() == null ? 0 : armies.visibleAt(s.objective().cityId()).size()
                + jdbc.queryForObject("SELECT count(*) FROM alliance_assignment WHERE order_id=? AND status IN ('PLANNED','MOVING','ARRIVED')", Integer.class, s.objective().id());
        Map<String, Integer> cityCounts = AllianceAiService.cityCounts(s.publicWorld());
        Map<String, Integer> rawScores = null;
        Map<String, List<String>> worldAdj = null;
        Set<String> passableFriendly = null;
        Map<String, Long> supplyBudgets = new java.util.HashMap<>();
        Map<String, Long> disbandFoodPending = new java.util.HashMap<>();
        Map<String, Long> soldierBudgets = new java.util.HashMap<>();
        for (var l : state.lands()) {
            supplyBudgets.put(l.id(), l.food());
            for (var st : l.soldiers()) {
                soldierBudgets.put(soldierKey(l.id(), st.type(), st.tier()), st.count());
            }
        }
        final String skipLandId = abandonedLandId;
        for (var army : candidates) {
            if (deploying >= quota || actions.size() >= MAX_ACTIONS) break;
            if (army.arrivesAt != null || army.destinationCityId != null) continue;
            var source = s.publicWorld().cities().stream().filter(c -> c.id().equals(army.cityId)).findFirst().orElse(null);
            if (source == null || source.battleActive() || !state.player().countryId().equals(source.countryId())) continue;
            long desiredFood = (long)Math.ceil(AllianceAiService.targetFood(army, participants));
            long soldierCount = army.slots.stream().mapToLong(CityArmy.Slot::count).sum();
            var supplyLand = state.lands().stream().filter(l -> l.cityId().equals(army.cityId) && !l.id().equals(skipLandId)).findFirst().orElse(null);
            if (soldierCount < AllianceAiService.MIN_SOLDIERS) {
                Action crippledAction = planCrippledArmy(s, state, source, army, soldierCount, supplyLand,
                        skipLandId, supplyBudgets, disbandFoodPending, soldierBudgets);
                if (crippledAction != null) {
                    actions.add(crippledAction);
                    if ("MARCH".equals(crippledAction.kind())) deploying++;
                    continue;
                }
            }
            if (army.food < desiredFood && supplyLand != null) {
                long needed = (long)Math.ceil(desiredFood - army.food);
                if (supplyBudgets.get(supplyLand.id()) >= needed) {
                    actions.add(new Action("RESUPPLY", "Prepare food before departure; keep the current soldiers.",
                            Map.of("armyId", army.id, "landId", supplyLand.id(), "food", desiredFood)));
                    supplyBudgets.compute(supplyLand.id(), (id, available) -> available-needed);
                    continue;
                }
            }
            // Do not abandon a city with visible incoming hostiles for a solo expedition.
            if (threatened(s,source)) continue;
            if (army.food < AllianceAiService.requiredFood(army, 1)) {
                if (supplyLand == null) {
                    long needed = (long)Math.ceil(desiredFood - army.food);
                    Set<String> supplyCities = new HashSet<>();
                    for (var l : state.lands()) {
                        if (!l.id().equals(skipLandId) && supplyBudgets.getOrDefault(l.id(), 0L) >= needed) {
                            supplyCities.add(l.cityId());
                        }
                    }
                    String nextHop = nextHopToCities(s.publicWorld(), army.cityId, state.player().countryId(), supplyCities);
                    if (nextHop != null) {
                        actions.add(new Action("MARCH", "Return toward a friendly land to resupply food.",
                                Map.of("armyId", army.id, "targetCity", nextHop, "resupplyReturn", true)));
                        deploying++;
                    }
                }
                continue;
            }
            if (rawScores == null) {
                rawScores = relations.rawScoresSnapshot();
                worldAdj = AllianceAiService.adjacency(s.publicWorld());
                passableFriendly = new HashSet<>();
                String myCountry = state.player().countryId();
                for (var c : s.publicWorld().cities()) {
                    if (myCountry.equals(c.countryId()) && !c.battleActive()) passableFriendly.add(c.id());
                }
            }
            var independent=independentAction(s,army,personality,cityCounts,rawScores,worldAdj,passableFriendly);
            if(independent!=null) { actions.add(independent); deploying++; continue; }
            // Alliance members keep unused reserves nearby rather than randomly roaming.
            if(s.allianceId()!=null) continue;
            List<String> targets = new ArrayList<>();
            for (var route : s.publicWorld().routes()) {
                String target = route.from().equals(army.cityId) ? route.to() : route.to().equals(army.cityId) ? route.from() : null;
                if (target != null && s.publicWorld().cities().stream().anyMatch(c -> c.id().equals(target)
                        && state.player().countryId().equals(c.countryId()) && !c.battleActive())) targets.add(target);
            }
            if (targets.isEmpty()) continue;
            java.util.Collections.shuffle(targets, new Random(army.id.hashCode() ^ s.observedAt().toEpochMilli()));
            actions.add(new Action("MARCH", "Deploy toward the half-army quota using a safe friendly route.",
                    Map.of("armyId", army.id, "targetCity", targets.getFirst())));
            deploying++;
        }

        // Persisted round-robin starting offset rotates first-priority land for shared money/action budget,
        // while iterating over all owned lands so multi-land bots keep every land active each turn.
        int landCount = state.lands().size();
        int maxUpgradesPerLand = landCount > 1 ? 2 : 4;
        String enemy = s.enemyType().isEmpty() || personality.militarySpecialist()
                ? switch(personality.preferredUnit) { case "CAVALRY" -> "INFANTRY"; case "ARCHER" -> "CAVALRY"; default -> "ARCHER"; }
                : s.enemyType();
        var preferredBarracks = counterBarracks(enemy);
        double foodPerSoldier = new com.fourbanners.server.battle.BattleEngine.Settings().foodPerSoldier;
        double recruitmentFood = AllianceAiService.MIN_SOLDIERS * AllianceAiService.TARGET_FOOD_ROUNDS * foodPerSoldier;
        double supplyPerSoldier = AllianceAiService.TARGET_FOOD_ROUNDS * foodPerSoldier;

        MeResponse.LandDto primaryLand = state.lands().get(landIndex % landCount);
        String primaryPurpose = null;
        String primaryReasonPrefix = "[" + personality.label + " · " + personality.purpose + "] ";

        for (int offset = 0; offset < landCount && actions.size() < MAX_ACTIONS; offset++) {
            MeResponse.LandDto land = state.lands().get((landIndex + offset) % landCount);
            if (land.id().equals(abandonedLandId)) continue;
            long wood = land.wood(), iron = land.iron(), food = supplyBudgets.getOrDefault(land.id(), land.food());

            // Determine short-term purpose from bot identity + this land's resources
            String purpose = choosePurpose(username, money, wood, iron, food, land, state, personality);
            if(s.allianceId()!=null && personality.cooperation>=1 && wood>=100 && iron>=100 && food>=100)
                purpose=s.objective()!=null && s.objective().kind().equals("DEFEND")?"defend alliance territory":"build army for alliance expansion";
            String reasonPrefix = "[" + personality.label + " · " + purpose + "] ";
            if (primaryPurpose == null) {
                primaryPurpose = purpose;
                primaryReasonPrefix = reasonPrefix;
                primaryLand = land;
            }

            // Expand leaders only when a new leader can command a supplied army; cautious personalities
            // retain a larger money reserve. The first leader still bootstraps a new player.
            if (!recruited && actions.size() < MAX_ACTIONS && state.recruitAvailableAt() == null
                    && money >= balances.current().recruitCost()) {
                boolean readyForLeader = land.soldiers().stream().anyMatch(v -> v.count() >= AllianceAiService.MIN_SOLDIERS)
                        && food >= recruitmentFood
                        && money >= Math.ceil(balances.current().recruitCost() * (1 + personality.caution));
                boolean needsLeader = state.leaders().size() < balances.current().maxLeaders()
                        && (state.leaders().isEmpty() || (readyForLeader
                        && state.leaders().stream().allMatch(l -> s.ownArmies().stream().anyMatch(a -> l.id().equals(a.leaderId)) || assignedLeaders.contains(l.id()))));
                if (needsLeader) {
                    actions.add(new Action("RECRUIT", reasonPrefix + "Recruit a leader for available soldiers while retaining an economy budget.", Map.of("cityId", land.cityId())));
                    money -= balances.current().recruitCost();
                    recruited = true;
                }
            }

            boolean[] occupied = new boolean[Balance.SLOTS];
            land.buildings().forEach(b -> occupied[b.slot()] = true);
            Set<Integer> pendingSlots = new HashSet<>();
            state.jobs().stream().filter(j -> "BUILD".equals(j.kind()) && land.id().equals(j.landId()))
                    .forEach(j -> { occupied[j.slot()] = true; pendingSlots.add(j.slot()); });

            // Need-based building: pick the most useful new building for this land
            List<Integer> emptySlots = new ArrayList<>();
            for (int slot = 0; slot < occupied.length; slot++) if (!occupied[slot]) emptySlots.add(slot);
            BuildingType needed = nextBuilding(purpose, money, wood, iron, food, land, occupied, enemy);
            if(!personality.economyBuilding.isEmpty() && wood>=150 && iron>=100 && food>=100 && money>=300
                    && land.buildings().stream().filter(b->personality.economyBuilding.equals(b.type())).count()<2)
                needed=BuildingType.parse(personality.economyBuilding);
            if(personality.militarySpecialist() && wood>=150 && iron>=100 && food>=100 && money>=300) {
                if(land.buildings().stream().noneMatch(b->b.type().equals(preferredBarracks.name())))
                    needed=preferredBarracks;
                else if(land.buildings().stream().noneMatch(b->b.type().equals("TECHNOLOGY")))
                    needed=BuildingType.TECHNOLOGY;
            } else if(needed==null && wood>=150 && iron>=100 && food>=100 && money>=300
                    && land.buildings().stream().anyMatch(b->BuildingType.parse(b.type())!=null && BuildingType.parse(b.type()).military())
                    && land.buildings().stream().noneMatch(b->b.type().equals("TECHNOLOGY"))) {
                needed=BuildingType.TECHNOLOGY;
            }
            if(needed!=null) {
                String plannedType=needed.name();
                if(state.jobs().stream().anyMatch(j->"BUILD".equals(j.kind()) && land.id().equals(j.landId()) && plannedType.equals(j.type())))needed=null;
            }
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

            // Train the unit that counters the expected enemy on this land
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
            if(!ready) {
                trainType=land.buildings().stream().filter(b->b.level()>=1).map(b->switch(b.type()) {
                    case "INFANTRY_BARRACKS" -> "INFANTRY";
                    case "CAVALRY_BARRACKS" -> "CAVALRY";
                    case "ARCHERY_RANGE" -> "ARCHER";
                    default -> "";
                }).filter(t->!t.isEmpty()).findFirst().orElse("");
                ready=!trainType.isEmpty();
            }
            if (ready && (purpose.contains("army") || purpose.contains("attack") || purpose.contains("defend"))) {
                var ut = com.fourbanners.server.economy.UnitType.parse(trainType);
                if (ut != null) {
                    int barracksLevel=land.buildings().stream().filter(b->b.type().equals(ut.building().name())).mapToInt(MeResponse.BuildingDto::level).max().orElse(0);
                    int tier=1;
                    for(int candidate=2;candidate<=Balance.TIERS;candidate++)
                        if(land.invented().contains(ut.name()+":"+candidate) && (candidate<3 || barracksLevel>=balances.current().rules().militaryMaxLevel()))tier=candidate;
                    final int trainingTier=tier;
                    long stock=land.soldiers().stream().filter(v->v.type().equals(ut.name()) && v.tier()==trainingTier).mapToLong(MeResponse.SoldierDto::count).sum();
                    long queued=state.jobs().stream().filter(j->"TRAIN".equals(j.kind()) && land.id().equals(j.landId()) && ut.name().equals(j.type()) && j.tier()==trainingTier).mapToLong(MeResponse.JobDto::count).sum();
                    var unit = balances.current().unitCost(ut, tier);
                    // Keep half the remaining resources for research, buildings and army supplies.
                    double affordable=Math.min(Math.min(unit.money()==0?Long.MAX_VALUE:money/2/unit.money(),unit.wood()==0?Long.MAX_VALUE:wood/2/unit.wood()),
                            Math.min(unit.iron()==0?Long.MAX_VALUE:iron/2/unit.iron(),unit.food()==0?Long.MAX_VALUE:food/2/unit.food()));
                    int count=(int)Math.max(0,Math.min(Math.min(personality.trainingBatch*5L,1000-stock-queued),affordable));
                    var trainingCost=unit.times(count);
                    if (count>0 && actions.size() < MAX_ACTIONS && money>=trainingCost.money() && wood >= trainingCost.wood()
                            && iron >= trainingCost.iron() && food >= trainingCost.food()) {
                        actions.add(new Action("TRAIN", reasonPrefix + "Train " + count + " tier " + tier + " " + trainType + " using completed inventions and available barracks.",
                                Map.of("landId", land.id(), "type", trainType, "tier", tier, "count", count)));
                        wood -= trainingCost.wood(); iron -= trainingCost.iron(); food -= trainingCost.food();
                        money-=trainingCost.money();
                    }
                }
            }

            if(land.buildings().stream().anyMatch(b->b.type().equals("TECHNOLOGY"))) {
                String researchUnit = personality.militarySpecialist()
                        ? personality.preferredUnit
                        : (!trainType.isEmpty() ? trainType : personality.preferredUnit);
                for(int tier=2;tier<=Balance.TIERS;tier++) {
                    if(land.invented().contains(researchUnit+":"+tier))continue;
                    final int researchTier=tier;
                    boolean pending=state.jobs().stream().anyMatch(j->"INVENT".equals(j.kind()) && land.id().equals(j.landId()) && researchUnit.equals(j.type()) && j.tier()==researchTier);
                    var cost=balances.current().invention().tier(tier).cost();
                    if(!pending && actions.size()<MAX_ACTIONS && money>=cost.money() && wood>=cost.wood() && iron>=cost.iron() && food>=cost.food()) {
                        actions.add(new Action("INVENT",reasonPrefix+"Unlock "+researchUnit+" tier "+tier+".",Map.of("landId",land.id(),"type",researchUnit,"tier",tier)));
                        money-=cost.money();wood-=cost.wood();iron-=cost.iron();food-=cost.food();
                    }
                    break; // Finish each invention before starting the next tier.
                }
            }

            // Specialists prioritize their barracks and technology; cap per-land upgrades so all lands get a share of the budget.
            var upgrades=new ArrayList<>(land.buildings());
            if(personality.militarySpecialist())upgrades.sort(java.util.Comparator.comparingInt(b->b.type().equals(preferredBarracks.name())?0:b.type().equals("TECHNOLOGY")?1:2));
            int upgradedOnLand = 0;
            for (MeResponse.BuildingDto building : upgrades) {
                if (actions.size() >= MAX_ACTIONS || upgradedOnLand >= maxUpgradesPerLand) break;
                if (pendingSlots.contains(building.slot())) continue;
                BuildingType type = BuildingType.parse(building.type());
                if (type == null || building.level() >= balances.current().maxLevel(type)) continue;
                if (!(personality.militarySpecialist() && (type==preferredBarracks || type==BuildingType.TECHNOLOGY)) && !supportsPurpose(type, purpose)) continue;
                Balance.Cost cost = balances.current().building(type).cost().times(building.level() + 1L);
                if (money < cost.money() || wood < cost.wood() || iron < cost.iron() || food < cost.food()) continue;
                actions.add(new Action("BUILD", reasonPrefix + "Upgrade " + type + " for " + purpose + ".",
                        Map.of("landId", land.id(), "slot", building.slot(), "type", type.name())));
                money -= cost.money(); wood -= cost.wood(); iron -= cost.iron(); food -= cost.food();
                upgradedOnLand++;
            }

            // Form an army on this land if a genuinely free leader is available.
            var leader = state.leaders().stream()
                    .filter(l -> s.ownArmies().stream().noneMatch(a -> l.id().equals(a.leaderId)) && !assignedLeaders.contains(l.id()))
                    .findFirst().orElse(null);
            if (leader != null && actions.size() < MAX_ACTIONS) {
                var stock = land.soldiers().stream().filter(v -> v.count() > 0)
                        .max(java.util.Comparator.comparingLong(MeResponse.SoldierDto::count)).orElse(null);
                long soldiers = stock == null ? 0 : Math.min(Math.min(stock.count(), leader.leadership() * 20L), (long)Math.floor(food / supplyPerSoldier));
                if (soldiers >= AllianceAiService.MIN_SOLDIERS) {
                    long usedFood = (long)Math.ceil(soldiers * supplyPerSoldier);
                    actions.add(new Action("FORM", reasonPrefix + "Form available soldiers across five slots with fifteen rounds of food.",
                            Map.of("landId", land.id(), "leaderId", leader.id(), "type", stock.type(),
                                   "tier", stock.tier(), "food", usedFood, "x", 10, "y", 10,
                                   "slots", 5, "totalCount", soldiers)));
                    assignedLeaders.add(leader.id());
                    food -= usedFood;
                }
            }
        }

        String summaryPurpose = primaryPurpose != null ? primaryPurpose : personality.purpose;

        // Expand within the same land limit as humans, prioritizing productive cities.
        if (!establishedLand
                && (summaryPurpose.contains("land") || summaryPurpose.contains("expand") || money > (personality==AiPersonality.EXPANDER?800:1500))
                && state.lands().size() < balances.current().maxLands() && actions.size() < MAX_ACTIONS && money >= balances.current().landCost()) {
            // Pick a friendly city that is not the current one
            String home = primaryLand.cityId();
            String country = state.player().countryId();
            for (var city : s.publicWorld().cities().stream().sorted(java.util.Comparator.comparingDouble(WorldService.CityDto::multiplier).reversed()).toList()) {
                if (country.equals(city.countryId()) && !home.equals(city.id()) && !city.battleActive()
                        && state.lands().stream().noneMatch(l -> l.cityId().equals(city.id()))) {
                    actions.add(new Action("ESTABLISH_LAND", primaryReasonPrefix + "Establish land in " + city.id() + ".",
                            Map.of("cityId", city.id())));
                    money -= balances.current().landCost();
                    break;
                }
            }
        }
        if(actions.size()<MAX_ACTIONS && money>Math.max(10000,balances.current().recruitCost()*2)) {
            var requests=s.allianceId()==null?List.<com.fourbanners.server.alliance.AllianceService.Order>of():alliances.orders(s.allianceId()).stream()
                    .filter(o->o.kind().equals("DONATE")&&o.status().equals("ACTIVE")&&o.expiresAt().isAfter(s.observedAt())).toList();
            var target=s.publicWorld().cities().stream().filter(c->state.player().countryId().equals(c.countryId())&&!c.battleActive())
                    .filter(c->defenses.status(c.id()).level()<3)
                    .max(java.util.Comparator.comparingDouble(c->donationScore(s,c,requests,personality))).orElse(null);
            if(target!=null && donationScore(s,target,requests,personality)>0) {
                long reserve=Math.max(10000,balances.current().recruitCost()*2);
                long amount=Math.min(200000-defenses.status(target.id()).donations(),Math.min(10000,(money-reserve)/5));
                if(amount>0)actions.add(new Action("DONATE","Fund home lands, frontier defenses or an alliance request while keeping an economy reserve.",Map.of("cityId",target.id(),"amount",amount)));
            }
        }
        List<Outcome> outcomes = new ArrayList<>();
        for (int i = 0; i < actions.size(); i++) outcomes.add(new Outcome(i, "PENDING", null, null));
        return new Plan(actions.isEmpty() ? "No affordable action for current purpose."
                : personality.label + " · " + summaryPurpose, List.copyOf(actions), outcomes);
    }



    private double donationScore(Snapshot s,WorldService.CityDto city,List<com.fourbanners.server.alliance.AllianceService.Order> requests,AiPersonality personality) {
        double score=s.privateState().lands().stream().anyMatch(l->l.cityId().equals(city.id()))?40:0;
        boolean frontier=s.publicWorld().routes().stream().anyMatch(r->{
            String next=r.from().equals(city.id())?r.to():r.to().equals(city.id())?r.from():null;
            return next!=null&&s.publicWorld().cities().stream().anyMatch(c->c.id().equals(next)&&c.countryId()!=null&&!city.countryId().equals(c.countryId()));
        });
        if(frontier)score+=60*personality.caution;
        score+=requests.stream().filter(o->o.cityId().equals(city.id())).mapToInt(com.fourbanners.server.alliance.AllianceService.Order::priority).max().orElse(0)*25*personality.cooperation;
        return score;
    }

    private boolean threatened(Snapshot s,WorldService.CityDto city) {
        return city.battleActive() || s.publicMovements().stream().anyMatch(m->city.id().equals(m.destinationCityId()) && !s.privateState().player().countryId().equals(m.countryId()));
    }

    /** First peaceful friendly hop toward the nearest target city, or null if none is reachable. */
    private String nextHopToCities(WorldService.WorldDto map, String fromCity, String country, Set<String> targetCities) {
        if (targetCities.isEmpty() || targetCities.contains(fromCity)) return null;
        Set<String> friendly = new HashSet<>();
        map.cities().stream().filter(c -> country.equals(c.countryId()) && !c.battleActive()).forEach(c -> friendly.add(c.id()));
        Map<String, String> previous = new java.util.HashMap<>();
        java.util.ArrayDeque<String> queue = new java.util.ArrayDeque<>();
        queue.add(fromCity);
        previous.put(fromCity, null);
        String reached = null;
        while (!queue.isEmpty()) {
            String current = queue.remove();
            if (!current.equals(fromCity) && targetCities.contains(current)) { reached = current; break; }
            for (var r : map.routes()) {
                String next = r.from().equals(current) ? r.to() : r.to().equals(current) ? r.from() : null;
                if (next != null && friendly.contains(next) && !previous.containsKey(next)) {
                    previous.put(next, current);
                    queue.add(next);
                }
            }
        }
        if (reached == null) return null;
        String hop = reached;
        while (previous.get(hop) != null && !previous.get(hop).equals(fromCity)) hop = previous.get(hop);
        return hop;
    }

    private Action independentAction(Snapshot s, CityArmy army, AiPersonality personality,
                                     Map<String, Integer> cityCounts, Map<String, Integer> rawScores,
                                     Map<String, List<String>> adj, Set<String> passable) {
        long count=army.slots.stream().mapToLong(CityArmy.Slot::count).sum();
        double food=AllianceAiService.requiredFood(army, 1);
        if(count<AllianceAiService.MIN_SOLDIERS || army.food<food) return null;
        Set<String> neighborIds = new HashSet<>(adj.getOrDefault(army.cityId, List.of()));
        var neighbours=s.publicWorld().cities().stream().filter(c->neighborIds.contains(c.id())).toList();
        String country=s.privateState().player().countryId();
        var defence=neighbours.stream().filter(c->country.equals(c.countryId())&&threatened(s,c))
                .max(java.util.Comparator.comparingDouble(WorldService.CityDto::multiplier));
        if(defence.isPresent()) return new Action("MARCH","Independently reinforce a publicly threatened friendly city.",Map.of("armyId",army.id,"targetCity",defence.get().id()));
        // Multi-hop (up to 3 hops) reinforcement toward publicly threatened friendly cities.
        var multiHopTargets = s.publicWorld().cities().stream()
                .filter(c -> country.equals(c.countryId()) && !c.id().equals(army.cityId) && threatened(s, c))
                .sorted(java.util.Comparator.comparingDouble(WorldService.CityDto::multiplier).reversed())
                .map(WorldService.CityDto::id).collect(java.util.stream.Collectors.toSet());
        if (!multiHopTargets.isEmpty()) {
            String nextHop = nextHopWithin(adj, passable, army.cityId, multiHopTargets, AllianceAiService.SOLO_DEFENSE_MAX_HOPS);
            if (nextHop != null) {
                return new Action("MARCH", "Reinforce a threatened friendly city within " + AllianceAiService.SOLO_DEFENSE_MAX_HOPS + " hops.", Map.of("armyId", army.id, "targetCity", nextHop));
            }
        }
        // Opportunistic solo attacks against publicly visible neutral or enemy-country garrisons.
        var combat = balances.current().combat().settings();
        for(var target:neighbours.stream()
                .filter(c -> !country.equals(c.countryId()) && !c.battleActive())
                .sorted(java.util.Comparator.comparingDouble(WorldService.CityDto::multiplier).reversed()).toList()) {
            var defenders=armies.visibleAt(target.id());
            if (army.food < AllianceAiService.requiredFood(army, defenders.size()+1)) continue;
            double enemy=AllianceAiService.defendingStrength(defenders,defenses.status(target.id()),combat);
            boolean contested=s.publicMovements().stream().anyMatch(m->target.id().equals(m.destinationCityId)&&!country.equals(m.countryId));
            double bar = target.countryId() == null
                    ? AllianceAiService.NEUTRAL_ATTACK_BAR
                    : com.fourbanners.server.world.CountryRelationService.attackBar(
                            relations.effectiveScore(country, target.countryId(), cityCounts, rawScores));
            if(!contested && AllianceAiService.effective(army,defenders,combat)>=enemy*bar*personality.caution) {
                String reason = target.countryId() == null
                        ? "Independent attack: sufficient strength and food against a visible neutral garrison."
                        : "Independent attack: sufficient strength and food against a rival country city.";
                return new Action("ATTACK", reason, Map.of("armyId", army.id, "targetCity", target.id()));
            }
        }
        return null;
    }

    private static String nextHopWithin(Map<String, List<String>> adj, Set<String> passable,
                                        String from, Set<String> targets, int maxHops) {
        if (targets.isEmpty() || targets.contains(from)) return null;
        Map<String, String> firstHop = new java.util.HashMap<>();
        Map<String, Integer> dist = new java.util.HashMap<>();
        java.util.ArrayDeque<String> q = new java.util.ArrayDeque<>();
        dist.put(from, 0);
        q.add(from);
        while (!q.isEmpty()) {
            String cur = q.remove();
            int d = dist.get(cur);
            if (d >= maxHops) continue;
            for (String next : adj.getOrDefault(cur, List.of())) {
                if (dist.containsKey(next)) continue;
                String hop = d == 0 ? next : firstHop.get(cur);
                if (targets.contains(next)) return hop;
                if (!passable.contains(next)) continue;
                dist.put(next, d + 1);
                firstHop.put(next, hop);
                q.add(next);
            }
        }
        return null;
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



    private String choosePurpose(String username, long money, long wood, long iron, long food,
                                 MeResponse.LandDto land, MeResponse state, AiPersonality personality) {
        // Resource emergencies take precedence over the persistent personality.
        String external = readExternalPurpose(username);
        if (external != null && !external.isBlank()) return external;
        boolean lowResources = wood < 100 || iron < 100 || food < 100;
        boolean hasFewLands = state.lands().size() < balances.current().maxLands();

        if (lowResources) return "build more resources";
        if (hasFewLands && money > 5000 && !personality.militarySpecialist()) return "establish another land";
        if ((personality==AiPersonality.BUILDER || personality==AiPersonality.MERCHANT)
                && land.buildings().stream().filter(b->!BuildingType.parse(b.type()).military()).count()>=4)
            return "build army and strengthen economy";
        return personality.purpose;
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

    private BuildingType nextBuilding(String purpose, long money, long wood, long iron, long food,
                                      MeResponse.LandDto land, boolean[] occupied,String enemy) {
        // Count existing buildings
        int markets = 0, lumber = 0, mines = 0, farms = 0, barracks = 0, warehouses = 0;
        for (var b : land.buildings()) {
            if ("MARKET".equals(b.type())) markets++;
            else if ("LUMBERYARD".equals(b.type())) lumber++;
            else if ("IRON_MINE".equals(b.type())) mines++;
            else if ("FARM".equals(b.type())) farms++;
            else if ("WAREHOUSE".equals(b.type())) warehouses++;
            else if (b.type() != null && b.type().contains("BARRACKS") || "ARCHERY_RANGE".equals(b.type())) barracks++;
        }
        // Money shortage is critical — build market first if few exist
        if (money < 300 && markets < 2 && hasEmpty(occupied)) return BuildingType.MARKET;
        // Resource shortages
        if (wood < 150 && lumber < 3 && hasEmpty(occupied)) return BuildingType.LUMBERYARD;
        if (iron < 100 && mines < 2 && hasEmpty(occupied)) return BuildingType.IRON_MINE;
        if (food < 100 && farms < 2 && hasEmpty(occupied)) return BuildingType.FARM;
        // Storage expansion when approaching warehouse cap
        long capThreshold = (long) Math.floor(land.capacity() * 0.75);
        if (warehouses < 2 && hasEmpty(occupied) && (wood >= capThreshold || iron >= capThreshold || food >= capThreshold)) {
            return BuildingType.WAREHOUSE;
        }
        // Purpose-driven military
        if ((purpose.contains("attack") || purpose.contains("army") || purpose.contains("defend"))
                && barracks < 1 && hasEmpty(occupied)) {
            return counterBarracks(enemy);
        }
        // Default: more economy if still short on anything
        if (markets < 3 && hasEmpty(occupied)) return BuildingType.MARKET;
        if (lumber < 4 && hasEmpty(occupied)) return BuildingType.LUMBERYARD;
        if (warehouses < 1 && land.capacity() < 5000 && hasEmpty(occupied)) return BuildingType.WAREHOUSE;
        return null;
    }

    private static String soldierKey(String landId, String type, int tier) {
        return landId + "\0" + type + "\0" + tier;
    }

    private Action planCrippledArmy(Snapshot s, MeResponse state, WorldService.CityDto source,
                                    CityArmy army, long soldierCount, MeResponse.LandDto supplyLand,
                                    String skipLandId, Map<String, Long> supplyBudgets,
                                    Map<String, Long> disbandFoodPending, Map<String, Long> soldierBudgets) {
        if (supplyLand != null) {
            var matching = supplyLand.soldiers().stream()
                    .filter(st -> st.type().equals(army.type))
                    .map(st -> new MeResponse.SoldierDto(st.type(), st.tier(),
                            soldierBudgets.getOrDefault(soldierKey(supplyLand.id(), st.type(), st.tier()), 0L)))
                    .filter(st -> st.count() > 0)
                    .sorted(java.util.Comparator.comparingInt(MeResponse.SoldierDto::tier).reversed())
                    .toList();
            long matchingTotal = matching.stream().mapToLong(MeResponse.SoldierDto::count).sum();
            if (soldierCount + matchingTotal >= AllianceAiService.MIN_SOLDIERS) {
                List<CityArmy.Slot> newSlots = new ArrayList<>();
                Map<Integer, Long> drawn = new java.util.HashMap<>();
                long currentTotal = 0;
                long capacity = army.leadership * 20L;
                for (var sl : army.slots) {
                    if (sl.count() > 0 && newSlots.size() < 5) {
                        newSlots.add(sl);
                        currentTotal += sl.count();
                    }
                }
                for (var st : matching) {
                    if (currentTotal >= capacity) break;
                    long canAdd = Math.min(st.count(), capacity - currentTotal);
                    int existingIdx = -1;
                    for (int i = 0; i < newSlots.size(); i++) {
                        if (newSlots.get(i).tier() == st.tier()) { existingIdx = i; break; }
                    }
                    if (existingIdx >= 0) {
                        var prev = newSlots.get(existingIdx);
                        newSlots.set(existingIdx, new CityArmy.Slot(prev.tier(), prev.count() + canAdd));
                        currentTotal += canAdd;
                        drawn.merge(st.tier(), canAdd, Long::sum);
                    } else if (newSlots.size() < 5) {
                        newSlots.add(new CityArmy.Slot(st.tier(), canAdd));
                        currentTotal += canAdd;
                        drawn.merge(st.tier(), canAdd, Long::sum);
                    }
                }
                while (newSlots.size() < 5) newSlots.add(new CityArmy.Slot(1, 0));
                double fps = new com.fourbanners.server.battle.BattleEngine.Settings().foodPerSoldier;
                long targetFood = (long) Math.ceil(currentTotal * AllianceAiService.TARGET_FOOD_ROUNDS * fps);
                long landFood = supplyBudgets.getOrDefault(supplyLand.id(), 0L);
                long pendingReturn = disbandFoodPending.getOrDefault(supplyLand.id(), 0L);
                long armyFoodFloor = (long) Math.floor(army.food);
                long nextFood = Math.min(targetFood, landFood + armyFoodFloor);
                if (nextFood < armyFoodFloor && landFood + pendingReturn + (army.food - nextFood) > supplyLand.capacity()) {
                    nextFood = armyFoodFloor;
                }
                if (currentTotal >= AllianceAiService.MIN_SOLDIERS && nextFood > 0) {
                    List<Map<String, Object>> slotArgs = newSlots.stream()
                            .map(sl -> Map.<String, Object>of("tier", sl.tier(), "count", sl.count()))
                            .toList();
                    drawn.forEach((tier, used) -> soldierBudgets.compute(
                            soldierKey(supplyLand.id(), army.type, tier),
                            (k, avail) -> Math.max(0L, (avail == null ? 0L : avail) - used)));
                    long foodDelta = nextFood - armyFoodFloor;
                    if (foodDelta > 0) {
                        supplyBudgets.compute(supplyLand.id(), (id, avail) -> Math.max(0L, avail - foodDelta));
                    } else if (foodDelta < 0) {
                        disbandFoodPending.merge(supplyLand.id(), -foodDelta, Long::sum);
                    }
                    return new Action("REINFORCE", "Reinforce crippled army from local reserves.",
                            Map.of("armyId", army.id, "landId", supplyLand.id(), "food", nextFood, "slots", slotArgs));
                }
            }
            long projectedFood = supplyBudgets.getOrDefault(supplyLand.id(), 0L)
                    + disbandFoodPending.getOrDefault(supplyLand.id(), 0L);
            if (!threatened(s, source) && projectedFood + army.food <= supplyLand.capacity()) {
                disbandFoodPending.merge(supplyLand.id(), (long) Math.ceil(army.food), Long::sum);
                return new Action("DISBAND", "Disband crippled army under 500 soldiers to free its leader.",
                        Map.of("armyId", army.id, "landId", supplyLand.id()));
            }
            return null;
        }
        if (!threatened(s, source)) {
            Set<String> ownLandCities = new HashSet<>();
            for (var l : state.lands()) {
                if (!l.id().equals(skipLandId)) ownLandCities.add(l.cityId());
            }
            String nextHop = nextHopToCities(s.publicWorld(), army.cityId, state.player().countryId(), ownLandCities);
            if (nextHop != null) {
                return new Action("MARCH", "Return crippled army to a friendly land to reinforce or disband.",
                        Map.of("armyId", army.id, "targetCity", nextHop, "resupplyReturn", true));
            }
        }
        return null;
    }

    private boolean hasEmpty(boolean[] occupied) {
        for (boolean o : occupied) if (!o) return true;
        return false;
    }

    private boolean supportsPurpose(BuildingType type, String purpose) {
        // Always useful to upgrade money, basic resources, and storage
        if (type == BuildingType.MARKET || type == BuildingType.LUMBERYARD
                || type == BuildingType.IRON_MINE || type == BuildingType.FARM
                || type == BuildingType.WAREHOUSE || type == BuildingType.TECHNOLOGY) return true;
        if (purpose.contains("attack") || purpose.contains("army") || purpose.contains("defend")) {
            return type == BuildingType.INFANTRY_BARRACKS || type == BuildingType.CAVALRY_BARRACKS
                    || type == BuildingType.ARCHERY_RANGE;
        }
        return false;
    }

    void executeReservedDecision(long decisionId, long userId) {
        while (Boolean.TRUE.equals(tx.execute(status -> executeNextChunkLocked(decisionId, userId)))) { }
    }

    private static boolean isPureEconomy(String kind) {
        return switch (kind) {
            case "RECRUIT", "DISMISS_LEADER", "ESTABLISH_LAND", "BUILD", "TRAIN", "INVENT" -> true;
            default -> false;
        };
    }

    private static EconomyService.BatchCommand toEconomyCommand(Action action) {
        Map<String, Object> a = action.arguments();
        return switch (action.kind()) {
            case "RECRUIT" -> new EconomyService.BatchCommand.Recruit(string(a, "cityId"));
            case "DISMISS_LEADER" -> new EconomyService.BatchCommand.DismissLeader(string(a, "leaderId"));
            case "ESTABLISH_LAND" -> new EconomyService.BatchCommand.EstablishLand(string(a, "cityId"));
            case "BUILD" -> new EconomyService.BatchCommand.Build(string(a, "landId"), integer(a, "slot"), string(a, "type"));
            case "TRAIN" -> new EconomyService.BatchCommand.Train(string(a, "landId"), string(a, "type"), integer(a, "tier"), integer(a, "count"));
            case "INVENT" -> new EconomyService.BatchCommand.Invent(string(a, "landId"), string(a, "type"), integer(a, "tier"));
            default -> throw new IllegalArgumentException("Not a pure economy action: " + action.kind());
        };
    }

    private boolean executeNextChunkLocked(long decisionId, long userId) {
        jdbc.execute("SET LOCAL lock_timeout = '500ms'");
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT status,plan::text FROM ai_decision WHERE id=? AND bot_user_id=? FOR UPDATE", decisionId, userId);
        if (rows.isEmpty() || !"RUNNING".equals(rows.getFirst().get("status"))) return false;
        Plan plan = readPlan((String) rows.getFirst().get("plan"));
        validate(plan);
        int start = -1;
        for (int i = 0; i < plan.outcomes().size(); i++) {
            if ("PENDING".equals(plan.outcomes().get(i).status())) { start = i; break; }
        }
        if (start < 0) {
            jdbc.update("UPDATE ai_decision SET status='EXECUTED' WHERE id=?", decisionId);
            return false;
        }
        if (isPureEconomy(plan.actions().get(start).kind())) {
            List<EconomyService.BatchCommand> batch = new ArrayList<>();
            int end = start;
            while (end < plan.actions().size()
                    && "PENDING".equals(plan.outcomes().get(end).status())
                    && isPureEconomy(plan.actions().get(end).kind())) {
                batch.add(toEconomyCommand(plan.actions().get(end)));
                end++;
            }
            EconomyService.BatchResult result = economy.executeBatch(userId, batch);
            for (int i = 0; i < result.succeeded(); i++) {
                plan.outcomes().set(start + i, new Outcome(start + i, "SUCCEEDED", null, null));
            }
            if (result.failure() != null) {
                int failedAt = start + result.succeeded();
                plan.outcomes().set(failedAt, new Outcome(failedAt, "FAILED", result.failure().code(), result.failure().getMessage()));
                for (int j = failedAt + 1; j < plan.actions().size(); j++) {
                    if ("PENDING".equals(plan.outcomes().get(j).status()))
                        plan.outcomes().set(j, new Outcome(j, "SKIPPED", "PRIOR_ACTION_FAILED", "A prior action failed."));
                }
                boolean priorSuccess = plan.outcomes().stream().anyMatch(o -> "SUCCEEDED".equals(o.status()));
                jdbc.update("UPDATE ai_decision SET plan=?::jsonb,status=? WHERE id=?", json(plan),
                        priorSuccess ? "PARTIAL" : "FAILED", decisionId);
                return false;
            }
            boolean complete = plan.outcomes().stream().noneMatch(o -> "PENDING".equals(o.status()));
            jdbc.update("UPDATE ai_decision SET plan=?::jsonb,status=? WHERE id=?", json(plan),
                    complete ? "EXECUTED" : "RUNNING", decisionId);
            return !complete;
        }
        int cursor = start;
        while (cursor < plan.actions().size()
                && "PENDING".equals(plan.outcomes().get(cursor).status())
                && !isPureEconomy(plan.actions().get(cursor).kind())) {
            int actionIndex = cursor;
            try {
                nestedTx.executeWithoutResult(status -> execute(userId, plan.actions().get(actionIndex)));
                plan.outcomes().set(actionIndex, new Outcome(actionIndex, "SUCCEEDED", null, null));
                cursor++;
            } catch (ApiException e) {
                plan.outcomes().set(actionIndex, new Outcome(actionIndex, "FAILED", e.code(), e.getMessage()));
                for (int j = actionIndex + 1; j < plan.actions().size(); j++) {
                    if ("PENDING".equals(plan.outcomes().get(j).status()))
                        plan.outcomes().set(j, new Outcome(j, "SKIPPED", "PRIOR_ACTION_FAILED", "A prior action failed."));
                }
                boolean priorSuccess = plan.outcomes().stream().anyMatch(o -> "SUCCEEDED".equals(o.status()));
                jdbc.update("UPDATE ai_decision SET plan=?::jsonb,status=? WHERE id=?", json(plan),
                        priorSuccess ? "PARTIAL" : "FAILED", decisionId);
                return false;
            }
        }
        boolean complete = plan.outcomes().stream().noneMatch(o -> "PENDING".equals(o.status()));
        jdbc.update("UPDATE ai_decision SET plan=?::jsonb,status=? WHERE id=?", json(plan),
                complete ? "EXECUTED" : "RUNNING", decisionId);
        return !complete;
    }

    private void execute(long userId, Action action) {
        Map<String, Object> a = action.arguments();
        if(action.kind().equals("MARCH") || action.kind().equals("ATTACK")) {
            balances.current(); armies.lockCommands();
            if(jdbc.queryForObject("SELECT count(*) FROM alliance_assignment a JOIN alliance_order o ON o.id=a.order_id WHERE a.army_id=?::uuid AND a.status IN ('PLANNED','MOVING','ARRIVED') AND o.status='ACTIVE' AND o.expires_at>?",
                    Integer.class,string(a,"armyId"),Timestamp.from(clock.instant()))>0)
                throw ApiException.conflict("ARMY_COMMITTED","Army is committed to an active alliance order.");
            var army=armies.projectedOwn(userId).stream().filter(v->v.id.equals(string(a,"armyId"))).findFirst().orElseThrow();
            String targetCity = string(a, "targetCity");
            var dest = world.city(targetCity);
            boolean friendlyResupplyReturn = action.kind().equals("MARCH")
                    && Boolean.TRUE.equals(a.get("resupplyReturn"))
                    && dest != null && army.countryId.equals(dest.countryId()) && !dest.battleActive();
            if(!friendlyResupplyReturn && army.food<AllianceAiService.requiredFood(army,armies.visibleAt(targetCity).size()+1))
                throw ApiException.conflict("INSUFFICIENT_RESOURCES","Resupply before departure.");
        }
        switch (action.kind()) {
            case "RESUPPLY" -> {
                var army = armies.projectedOwn(userId).stream().filter(v -> v.id.equals(string(a,"armyId"))).findFirst().orElseThrow();
                var slots = new ArrayList<>(army.slots);
                while(slots.size()<5)slots.add(new CityArmy.Slot(1,0));
                armies.supplies(userId, army.id, new CityArmyService.Supplies(string(a,"landId"), slots, (double)longVal(a,"food")));
            }
            case "REINFORCE" -> {
                var rawSlots = (List<?>) a.get("slots");
                var slots = new ArrayList<CityArmy.Slot>();
                if (rawSlots != null) {
                    for (Object obj : rawSlots) {
                        @SuppressWarnings("unchecked")
                        var m = (Map<String, Object>) obj;
                        slots.add(new CityArmy.Slot(integer(m, "tier"), longVal(m, "count")));
                    }
                }
                while (slots.size() < 5) slots.add(new CityArmy.Slot(1, 0));
                armies.supplies(userId, string(a, "armyId"), new CityArmyService.Supplies(string(a, "landId"), slots, (double) longVal(a, "food")));
            }
            case "DISBAND" -> armies.disband(userId, string(a, "armyId"), string(a, "landId"));
            case "DONATE" -> defenses.donate(userId,string(a,"cityId"),longVal(a,"amount"));
            case "RECRUIT" -> economy.recruit(userId, string(a, "cityId"));
            case "DISMISS_LEADER" -> economy.dismissLeader(userId,string(a,"leaderId"));
            case "ABANDON_LAND" -> economy.abandonLand(userId,string(a,"landId"));
            case "BUILD" -> economy.build(userId, string(a, "landId"), integer(a, "slot"), string(a, "type"));
            case "TRAIN" -> economy.train(userId, string(a, "landId"), string(a, "type"), integer(a, "tier"), integer(a, "count"));
            case "INVENT" -> economy.invent(userId, string(a, "landId"), string(a, "type"), integer(a, "tier"));
            case "MARCH" -> armies.march(userId, string(a, "armyId"), string(a, "targetCity"));
            case "ATTACK" -> armies.attack(userId, string(a, "armyId"), string(a, "targetCity"));
            case "SCOUT" -> throw ApiException.conflict("SCOUT_UNAVAILABLE", "Scouting must not execute a hostile attack.");
            case "ESTABLISH_LAND" -> economy.establishLand(userId, string(a, "cityId"));
            case "FORM" -> {
                int slots = integer(a, "slots");
                if (slots < 1) slots = 1;
                var slotList = new java.util.ArrayList<CityArmy.Slot>();
                if (a.containsKey("totalCount")) slotList.addAll(CityArmy.distribute(integer(a, "tier"), longVal(a, "totalCount")));
                else for (int i = 0; i < slots; i++) slotList.add(new CityArmy.Slot(integer(a, "tier"), integer(a, "count")));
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
            if (a == null || a.arguments() == null || !List.of("DISMISS_LEADER", "ABANDON_LAND", "RESUPPLY", "REINFORCE", "DISBAND", "DONATE", "RECRUIT", "BUILD", "TRAIN", "INVENT", "MARCH", "ATTACK", "ESTABLISH_LAND", "FORM", "SCOUT").contains(a.kind()))
                throw new IllegalArgumentException("Malformed or unsupported AI action");
            switch (a.kind()) {
                case "RESUPPLY" -> { string(a.arguments(),"armyId");string(a.arguments(),"landId");longVal(a.arguments(),"food"); }
                case "REINFORCE" -> {
                    string(a.arguments(), "armyId");
                    string(a.arguments(), "landId");
                    longVal(a.arguments(), "food");
                    if (!(a.arguments().get("slots") instanceof List<?> list) || list.isEmpty() || list.size() > 5)
                        throw new IllegalArgumentException("Invalid slots");
                }
                case "DISBAND" -> { string(a.arguments(), "armyId"); string(a.arguments(), "landId"); }
                case "DONATE" -> { string(a.arguments(),"cityId");longVal(a.arguments(),"amount"); }
                case "RECRUIT" -> string(a.arguments(), "cityId");
                case "DISMISS_LEADER" -> string(a.arguments(),"leaderId");
                case "ABANDON_LAND" -> string(a.arguments(),"landId");
                case "BUILD" -> {
                    string(a.arguments(), "landId"); string(a.arguments(), "type"); integer(a.arguments(), "slot");
                }
                case "TRAIN" -> {
                    string(a.arguments(), "landId"); string(a.arguments(), "type");
                    integer(a.arguments(), "tier"); integer(a.arguments(), "count");
                }
                case "INVENT" -> {
                    string(a.arguments(), "landId"); string(a.arguments(), "type"); integer(a.arguments(), "tier");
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
