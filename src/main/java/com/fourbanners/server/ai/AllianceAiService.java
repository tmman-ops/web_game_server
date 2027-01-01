package com.fourbanners.server.ai;

import java.time.*;
import java.sql.Timestamp;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fourbanners.server.alliance.AllianceService;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.world.*;

/** Rules-based cooperation. Reads public military state, never opponents' economy or private orders. */
@Service
public class AllianceAiService {
    public static final int MIN_SOLDIERS = 500;
    public static final int TARGET_FOOD_ROUNDS = 15;
    public static final double NEUTRAL_ATTACK_BAR = 1.10;
    public static final double INCOMING_HOSTILE_MARGIN = 1.15;
    public static final double IMMEDIATE_DEFEND_RATIO = 0.65;
    public static final int SOLO_DEFENSE_MAX_HOPS = 3;
    private static final int MAX_CONCURRENT_DEFENSE_ORDERS = 2;
    private static final int MAX_CONCURRENT_ATTACK_ORDERS = 2; // 1 normal + 1 retake
    private static final int OPEN_RECRUIT_MIN_MEMBERS = 4;
    private static final double WAR_RANK_BONUS = 45.0;
    private static final double HOSTILE_RANK_BONUS = 25.0;
    private static final double NEUTRAL_COUNTRY_RANK_BONUS = 10.0;
    private static final double FRIENDLY_RANK_PENALTY = -15.0;
    private static final double WEAK_TARGET_RANK_BONUS = 20.0;
    private static final Duration DEFENSE_CHECK_INTERVAL = Duration.ofSeconds(30);
    private static final Duration RETAKE_WATCH_TTL = Duration.ofMinutes(15);
    private record RetakeWatch(String stagingCityId, String targetCityId, Instant expiresAt) {}
    static double requiredFood(CityArmy army, int participatingArmies) {
        return foodPerRound(army) * (participatingArmies >= 40 ? TARGET_FOOD_ROUNDS : 10);
    }
    static double targetFood(CityArmy army, int participatingArmies) {
        return foodPerRound(army) * (participatingArmies >= 40 ? 25 : TARGET_FOOD_ROUNDS);
    }
    private static double foodPerRound(CityArmy army) {
        return army.slots.stream().mapToLong(CityArmy.Slot::count).sum() * new com.fourbanners.server.battle.BattleEngine.Settings().foodPerSoldier;
    }
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AllianceAiService.class);
    private static final Duration DECISION_INTERVAL = Duration.ofMinutes(30);
    private static final int PLAYERS_PER_ALLIANCE = 6;
    private static final int MAX_SOCIAL_BOTS_PER_TICK = 20;
    private static final int MAX_PLANS_PER_TICK = 10;
    private final JdbcTemplate jdbc;
    private final AllianceService alliances;
    private final CityArmyService armies;
    private final WorldService world;
    private final BalanceService balances;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final TransactionTemplate tx;
    private final CityDefenseService defenses;
    private final CountryRelationService relations;
    // In-memory 30s throttle (single server instance; move to DB if running multiple instances).
    private volatile Instant nextGlobalDefenseScan = Instant.EPOCH;
    // Active/recent ASSEMBLE staging watches keyed by allianceId -> (targetCityId -> watch).
    private final java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.ConcurrentHashMap<String, RetakeWatch>> pendingRetakes = new java.util.concurrent.ConcurrentHashMap<>();
    public AllianceAiService(JdbcTemplate jdbc,AllianceService alliances,CityArmyService armies,WorldService world,
                             BalanceService balances,ObjectMapper mapper,Clock clock,PlatformTransactionManager tm,
                             CityDefenseService defenses,CountryRelationService relations) {
        this.defenses=defenses;
        this.relations=relations;
        this.jdbc=jdbc;this.alliances=alliances;this.armies=armies;this.world=world;this.balances=balances;this.mapper=mapper;this.clock=clock;
        tx=new TransactionTemplate(tm);tx.setTimeout(15);
    }
    /** Isolated short transactions prevent one slow alliance or lock conflict from rolling back other alliances' orders. */
    public void tick() {
        if (armies.hasDueArrivals()) {
            runUnit("settleArrivals", () -> {
                balances.current();
                armies.lockCommands();
                armies.settleArrivals();
            });
        }
        Set<Long> handledOrders = new HashSet<>();
        Instant now = clock.instant();
        // Fast reactive defense & retake check (throttled to 30s globally so idle ticks never poll publicMovements).
        // Runs BEFORE active-order reviews so Priority 5 defense claims idle armies before ATTACK orders.
        if (!now.isBefore(nextGlobalDefenseScan)) {
            nextGlobalDefenseScan = now.plus(DEFENSE_CHECK_INTERVAL);
            var publicMap = world.world();
            var publicMoves = armies.publicMovements();
            Set<String> threatenedCountries = new HashSet<>();
            for (var c : publicMap.cities()) {
                if (c.battleActive() && c.countryId() != null) threatenedCountries.add(c.countryId());
            }
            if (!publicMoves.isEmpty()) {
                Map<String, String> ownerByCity = new HashMap<>(publicMap.cities().size() * 2);
                for (var c : publicMap.cities()) ownerByCity.put(c.id(), c.countryId());
                for (var m : publicMoves) {
                    String destOwner = ownerByCity.get(m.destinationCityId);
                    if (destOwner != null && !destOwner.equals(m.countryId)) threatenedCountries.add(destOwner);
                }
            }
            // Prune expired retake watches and gather alliances that still have pending retake targets.
            Set<Long> retakeAlliances = new HashSet<>();
            pendingRetakes.entrySet().removeIf(entry -> {
                entry.getValue().values().removeIf(w -> !now.isBefore(w.expiresAt()));
                if (entry.getValue().isEmpty()) return true;
                retakeAlliances.add(entry.getKey());
                return false;
            });
            LinkedHashSet<Long> candidateAlliances = new LinkedHashSet<>(retakeAlliances);
            if (!threatenedCountries.isEmpty()) {
                String placeholders = String.join(",", Collections.nCopies(threatenedCountries.size(), "?"));
                List<Object> args = new ArrayList<>(threatenedCountries);
                candidateAlliances.addAll(jdbc.queryForList(
                        "SELECT a.id FROM alliance a JOIN game_user u ON u.id=a.leader_id "
                                + "WHERE u.is_bot AND a.country_id IN (" + placeholders + ") ORDER BY a.id",
                        Long.class, args.toArray()));
            }
            if (!candidateAlliances.isEmpty()) {
                Map<String, List<CityArmy>> visibleCache = new HashMap<>();
                Map<String, List<String>> adj = adjacency(publicMap);
                Map<String, Integer> cityCounts = cityCounts(publicMap);
                Map<String, Integer> rawScores = retakeAlliances.isEmpty() ? Map.of() : relations.rawScoresSnapshot();
                for (long id : candidateAlliances) {
                    boolean[] issued = {false};
                    runUnit("defend:" + id, () -> {
                        balances.current();
                        armies.lockCommands();
                        var group = alliances.group(id);
                        if (reactToThreats(group, publicMap, publicMoves, adj, cityCounts, rawScores, visibleCache) != null) {
                            issued[0] = true;
                            processActiveOrders(group);
                        }
                    });
                    if (issued[0]) handledOrders.add(id);
                }
            }
        }
        for(long id:jdbc.queryForList("SELECT DISTINCT alliance_id FROM alliance_order WHERE status='ACTIVE' ORDER BY alliance_id",Long.class)) {
            if (handledOrders.contains(id)) continue;
            handledOrders.add(id);
            processAllianceOrders(id);
        }
        for(long bot:jdbc.queryForList("SELECT user_id FROM ai_bot WHERE next_alliance_at<=? ORDER BY next_alliance_at,ordinal LIMIT ?",
                Long.class,Timestamp.from(clock.instant()),MAX_SOCIAL_BOTS_PER_TICK)) {
            runUnit("chooseAlliance:" + bot, () -> {
                balances.current();
                armies.lockCommands();
                String reason=chooseAlliance(bot);
                jdbc.update("UPDATE ai_bot SET next_alliance_at=?,last_alliance_reason=? WHERE user_id=?",
                        Timestamp.from(clock.instant().plus(DECISION_INTERVAL)),reason,bot);
            });
        }
        for(long id:jdbc.queryForList("SELECT a.id FROM alliance a JOIN game_user u ON u.id=a.leader_id WHERE u.is_bot AND a.next_plan_at<=? ORDER BY a.next_plan_at,a.id LIMIT ?",
                Long.class,Timestamp.from(clock.instant()),MAX_PLANS_PER_TICK)) {
            runUnit("plan:" + id, () -> {
                balances.current();
                armies.lockCommands();
                var group=alliances.group(id);
                Instant next=jdbc.queryForObject("SELECT next_plan_at FROM alliance WHERE id=?",Timestamp.class,id).toInstant();
                if(clock.instant().isBefore(next)) return;
                recruit(group);
                boolean hadActiveAttack = alliances.orders(id).stream()
                        .anyMatch(o->o.status().equals("ACTIVE") && o.kind().equals("ATTACK"));
                String reason = hadActiveAttack ? "Keep the active objective." : plan(group);
                jdbc.update("UPDATE alliance SET last_plan_at=?,next_plan_at=?,last_plan_reason=? WHERE id=?",
                        Timestamp.from(clock.instant()),Timestamp.from(clock.instant().plus(DECISION_INTERVAL)),reason,id);
                if(!hadActiveAttack || !handledOrders.contains(id)) {
                    processActiveOrders(group);
                }
            });
        }
    }

    /** Immediately evaluate and schedule active orders for a single alliance in an isolated transaction. */
    public void processAllianceOrders(long allianceId) {
        runUnit("activeOrders:" + allianceId, () -> {
            balances.current();
            armies.lockCommands();
            processActiveOrders(alliances.group(allianceId));
        });
    }

    private void runUnit(String label, Runnable work) {
        try {
            tx.executeWithoutResult(status -> {
                jdbc.execute("SET LOCAL lock_timeout = '3000ms'");
                work.run();
            });
        } catch (Exception e) {
            log.warn("Alliance AI unit {} skipped: {}", label, e.getMessage());
        }
    }

    private void processActiveOrders(AllianceService.Group group) {
        var activeOrders = alliances.orders(group.id()).stream()
                .filter(o -> o.status().equals("ACTIVE"))
                .sorted(Comparator.comparingInt(AllianceService.Order::priority).reversed().thenComparingLong(AllianceService.Order::id))
                .toList();
        if (activeOrders.isEmpty()) return;
        Map<Long, Instant> reviewsByOrder = new HashMap<>();
        jdbc.query("SELECT id, next_review_at FROM alliance_order WHERE alliance_id=? AND status='ACTIVE'",
                rs -> {
                    reviewsByOrder.put(rs.getLong(1), rs.getTimestamp(2).toInstant());
                }, group.id());
        Set<Long> ordersWithPendingWork = new HashSet<>(jdbc.queryForList(
                "SELECT DISTINCT a.order_id FROM alliance_assignment a JOIN alliance_order o ON o.id=a.order_id "
                        + "WHERE o.alliance_id=? AND o.status='ACTIVE' AND a.status IN ('PLANNED','MOVING')",
                Long.class, group.id()));
        Map<String, WorldService.CityDto> cityById = null;
        Set<String> friendly = null;
        Map<String, List<String>> adj = null;
        Instant now = clock.instant();
        for (var order : activeOrders) {
            var target = cityById != null ? cityById.get(order.cityId()) : world.city(order.cityId());
            if (target == null) target = world.city(order.cityId());
            boolean isFriendly = group.countryId().equals(target.countryId());
            if ((order.kind().equals("ATTACK") && isFriendly) || (!order.kind().equals("ATTACK") && !isFriendly)) {
                end(order, isFriendly ? "COMPLETED" : "INVALIDATED", "Target ownership changed; existing travel continues.");
                continue;
            }
            if (order.kind().equals("DEFEND") && !now.isBefore(order.expiresAt().minusSeconds(60))
                    && isCityThreatened(target, group.countryId())) {
                Instant extended = now.plusSeconds(120);
                jdbc.update("UPDATE alliance_order SET expires_at=? WHERE id=?", Timestamp.from(extended), order.id());
                order = new AllianceService.Order(order.id(), order.allianceId(), order.kind(), order.cityId(),
                        order.arriveAt(), order.priority(), order.status(), order.reason(), extended);
            } else if (order.kind().equals("ASSEMBLE") && !now.isBefore(order.expiresAt().minusSeconds(60))
                    && hasThreatenedRetakeWatch(group.id(), order.cityId(), now)) {
                Instant extended = now.plusSeconds(120);
                jdbc.update("UPDATE alliance_order SET expires_at=? WHERE id=?", Timestamp.from(extended), order.id());
                order = new AllianceService.Order(order.id(), order.allianceId(), order.kind(), order.cityId(),
                        order.arriveAt(), order.priority(), order.status(), order.reason(), extended);
            }
            if (!now.isBefore(order.expiresAt())) {
                end(order, "EXPIRED", "Arrival window ended; existing travel and combat continue.");
                continue;
            }
            // Donation requests guide each player's economy decision, never deploy armies.
            if (order.kind().equals("DONATE")) {
                if (jdbc.queryForObject("SELECT defense_donations FROM city WHERE id=?", Long.class, order.cityId()) >= 200000)
                    end(order, "COMPLETED", "City defense fully funded.");
                continue;
            }
            Instant review = reviewsByOrder.getOrDefault(order.id(), Instant.EPOCH);
            boolean reviewDue = !now.isBefore(review) && (!order.kind().equals("ATTACK") || now.isBefore(order.arriveAt()));
            boolean hasWork = ordersWithPendingWork.contains(order.id());
            if (!reviewDue && !hasWork) continue;
            if (cityById == null) {
                var map = world.world();
                cityById = new HashMap<>(map.cities().size() * 2);
                friendly = new HashSet<>();
                for (var c : map.cities()) {
                    cityById.put(c.id(), c);
                    if (group.countryId().equals(c.countryId()) && !c.battleActive()) friendly.add(c.id());
                }
                adj = adjacency(map);
            }
            Map<String, String> nextHop = reversePaths(adj, friendly, order.cityId());
            if (reviewDue) {
                assess(group, order, cityById, adj, nextHop);
                jdbc.update("UPDATE alliance_order SET next_review_at=? WHERE id=?", Timestamp.from(now.plusSeconds(30)), order.id());
            }
            execute(group, order, cityById, nextHop);
        }
    }

    /** Social decisions use country population and public alliance summaries, not enemy private state. */
    private String chooseAlliance(long bot) {
        var personality=AiPersonality.valueOf(jdbc.queryForObject("SELECT personality FROM ai_bot WHERE user_id=?",String.class,bot));
        var groups=alliances.list(bot);
        Long joined=alliances.membership(bot);
        var current=joined==null?null:alliances.group(joined);
        if(current!=null) {
            if(current.leaderId()==bot) return "Stay: already leading an alliance.";
            if(!Boolean.TRUE.equals(jdbc.queryForObject("SELECT is_bot FROM game_user WHERE id=?",Boolean.class,current.leaderId())))
                return "Stay: preserve membership of the human-led alliance.";
            if(alliances.orders(current.id()).stream().anyMatch(o->o.status().equals("ACTIVE"))) return "Stay: the alliance has an active objective.";
            if(current.members()<4) return "Stay: help the current alliance grow.";
        }
        int population=jdbc.queryForObject("SELECT count(*) FROM player_state WHERE country_id=?",Integer.class,alliances.country(bot));
        int desired=Math.max(1,(population+PLAYERS_PER_ALLIANCE-1)/PLAYERS_PER_ALLIANCE);
        boolean founder=Set.of(AiPersonality.EXPANDER,AiPersonality.VANGUARD,AiPersonality.TACTICIAN,AiPersonality.RIDER).contains(personality);
        var available=groups.stream().filter(g->alliances.canJoin(bot,g)).toList();
        if((groups.size()<desired && founder) || (current==null && available.isEmpty())) {
            if(current!=null) alliances.leave(bot);
            int ordinal=jdbc.queryForObject("SELECT ordinal FROM ai_bot WHERE user_id=?",Integer.class,bot);
            String countryName=jdbc.queryForObject("SELECT name_zh FROM country WHERE id=?",String.class,alliances.country(bot));
            alliances.create(bot,countryName+"·遠征軍團·"+ordinal);
            return "Founded an alliance: country growth or lack of available membership space.";
        }
        var preferred=available.stream().max(Comparator.comparingDouble(g->allianceScore(bot,personality,g))).orElse(null);
        if(preferred==null) return "Wait: no available alliance to join.";
        // Existing members need a clear improvement; stable preferences prevent switching every review.
        if(current!=null && current.members()<=current.capacity() && allianceScore(bot,personality,preferred)<allianceScore(bot,personality,current)+15)
            return "Stay: no clearly better alliance for this personality.";
        if(current!=null) alliances.leave(bot);
        alliances.join(bot,preferred.id());
        return "Joined "+preferred.name()+": preferred size, success and individual affinity.";
    }

    private double allianceScore(long bot,AiPersonality personality,AllianceService.Group group) {
        double fullness=(double)group.members()/group.capacity();
        boolean smaller=Set.of(AiPersonality.EXPANDER,AiPersonality.BUILDER,AiPersonality.MERCHANT).contains(personality);
        double size=30*(smaller?1-fullness:fullness)*personality.cooperation;
        double success=Math.min(20,Math.log1p(group.kills())*2)/personality.caution;
        // Stable per-player affinity, rather than always selecting the first database row.
        return size+success+new SplittableRandom(bot*31+group.id()*17).nextDouble(10);
    }
    /** Policy changes happen on the commander clock, and never expel existing members. */
    private void recruit(AllianceService.Group group) {
        var profiles=jdbc.queryForList("SELECT personality FROM ai_bot WHERE user_id=?",String.class,group.leaderId());
        var personality=profiles.isEmpty()?AiPersonality.BALANCED:AiPersonality.valueOf(profiles.getFirst());
        int minimum=switch(personality) {
            case TACTICIAN -> Math.min(3,alliances.playerLevel(group.leaderId()));
            case VANGUARD,RIDER,ARCHER -> Math.min(2,alliances.playerLevel(group.leaderId()));
            default -> 1;
        };
        boolean inviteOnly=personality==AiPersonality.TACTICIAN || personality==AiPersonality.GUARDIAN;
        int places=Math.max(0,group.capacity()-group.members());
        List<Map<String,Object>> candidates = (inviteOnly && places > 0)
                ? jdbc.queryForList("SELECT u.id,u.username FROM game_user u JOIN player_state p ON p.user_id=u.id WHERE u.is_bot AND p.country_id=? AND NOT EXISTS(SELECT 1 FROM alliance_member m WHERE m.user_id=u.id) AND NOT EXISTS(SELECT 1 FROM alliance_invitation i WHERE i.user_id=u.id AND i.alliance_id=?) ORDER BY u.id",group.countryId(),group.id())
                : List.of();
        int invited = 0;
        if (inviteOnly && places > 0) {
            for (var candidate : candidates) {
                long user=((Number)candidate.get("id")).longValue();
                if(alliances.playerLevel(user)<minimum) continue;
                alliances.invite(group.leaderId(),group.id(),candidate.get("username").toString());
                invited++;
                if(--places==0) break;
            }
        }
        // Prevent small invite-only alliances from staying permanently stuck when no unaffiliated bots remain.
        if (inviteOnly && group.members() < OPEN_RECRUIT_MIN_MEMBERS && places > 0 && invited == 0) {
            Integer pending = jdbc.queryForObject("SELECT count(*) FROM alliance_invitation WHERE alliance_id=?", Integer.class, group.id());
            if (pending == null || pending == 0) {
                inviteOnly = false;
            }
        }
        alliances.recruitment(group.leaderId(),group.id(),new AllianceService.Recruitment(minimum,inviteOnly));
    }
    private List<Long> bots(long alliance) {
        return jdbc.queryForList("SELECT m.user_id FROM alliance_member m JOIN game_user u ON u.id=m.user_id WHERE m.alliance_id=? AND u.is_bot ORDER BY m.user_id",Long.class,alliance);
    }
    private Map<Long, AiPersonality> botPersonalities(long alliance) {
        Map<Long, AiPersonality> result = new LinkedHashMap<>();
        jdbc.query("SELECT m.user_id, b.personality FROM alliance_member m JOIN game_user u ON u.id=m.user_id "
                + "LEFT JOIN ai_bot b ON b.user_id=m.user_id WHERE m.alliance_id=? AND u.is_bot ORDER BY m.user_id",
                rs -> {
                    String p = rs.getString(2);
                    result.put(rs.getLong(1), p == null ? AiPersonality.BALANCED : AiPersonality.valueOf(p));
                }, alliance);
        return result;
    }
    private List<CityArmy> allBotArmies(long alliance) {
        return jdbc.query("SELECT a.state::text FROM army a JOIN alliance_member m ON m.user_id=a.user_id "
                + "JOIN game_user u ON u.id=a.user_id WHERE m.alliance_id=? AND u.is_bot ORDER BY a.user_id, a.id",
                (rs, i) -> readArmy(rs.getString(1)), alliance);
    }
    static Map<String, Integer> cityCounts(WorldService.WorldDto map) {
        Map<String, Integer> counts = new HashMap<>();
        for (var c : map.cities()) {
            if (c.countryId() != null) counts.merge(c.countryId(), 1, Integer::sum);
        }
        return counts;
    }

    double attackBar(String viewerCountry, String targetCountry,
                     Map<String, Integer> cityCounts, Map<String, Integer> rawScores) {
        if (targetCountry == null) return NEUTRAL_ATTACK_BAR;
        return CountryRelationService.attackBar(relations.effectiveScore(viewerCountry, targetCountry, cityCounts, rawScores));
    }

    private Set<String> humanUserIds(String countryId) {
        Set<String> ids = new HashSet<>();
        for (Long id : jdbc.queryForList(
                "SELECT u.id FROM game_user u JOIN player_state p ON p.user_id=u.id WHERE p.country_id=? AND NOT u.is_bot",
                Long.class, countryId)) {
            ids.add(String.valueOf(id));
        }
        return ids;
    }

    /**
     * Counts public friendly support strength without automating or double-counting own alliance armies:
     * - Friendly human armies stationed at, visibly marching to, or adjacent (1 hop) to the target city.
     * - Other friendly AI alliances' armies visibly stationed at or marching to the target city.
     */
    private double friendlySupportStrength(String countryId, String targetCityId,
                                           List<CityArmy> defenders, List<CityArmy> movements,
                                           Map<String, List<String>> adj, Map<String, WorldService.CityDto> cityById,
                                           Set<String> humans, Set<String> ownBotArmyIds,
                                           Map<String, List<CityArmy>> visibleCache,
                                           com.fourbanners.server.battle.BattleEngine.Settings combat) {
        double support = 0;
        Set<String> counted = new HashSet<>(ownBotArmyIds);
        // 1. Friendly armies stationed at target
        for (var a : visibleCache.computeIfAbsent(targetCityId, armies::visibleAt)) {
            if (countryId.equals(a.countryId) && counted.add(a.id)) {
                support += effective(a, defenders, combat);
            }
        }
        // 2. Friendly armies visibly marching to target
        for (var a : movements) {
            if (countryId.equals(a.countryId) && targetCityId.equals(a.destinationCityId) && counted.add(a.id)) {
                support += effective(a, defenders, combat);
            }
        }
        // 3. Friendly human armies stationed at adjacent friendly cities (near target)
        if (!humans.isEmpty()) {
            for (String neighbor : adj.getOrDefault(targetCityId, List.of())) {
                var nCity = cityById.get(neighbor);
                if (nCity == null || !countryId.equals(nCity.countryId())) continue;
                for (var a : visibleCache.computeIfAbsent(neighbor, armies::visibleAt)) {
                    if (a.ownerId != null && humans.contains(a.ownerId) && a.arrivesAt == null && counted.add(a.id)) {
                        support += effective(a, defenders, combat);
                    }
                }
            }
        }
        return support;
    }

    private boolean isCityThreatened(WorldService.CityDto city, String countryId) {
        if (city == null) return false;
        if (city.battleActive()) return true;
        return armies.publicMovements().stream()
                .anyMatch(m -> city.id().equals(m.destinationCityId) && !countryId.equals(m.countryId));
    }

    private boolean hasThreatenedRetakeWatch(long allianceId, String stagingCityId, Instant now) {
        var watches = pendingRetakes.get(allianceId);
        if (watches == null || watches.isEmpty()) return false;
        for (var w : watches.values()) {
            if (stagingCityId.equals(w.stagingCityId()) && now.isBefore(w.expiresAt())) {
                var target = world.city(w.targetCityId());
                if (target != null && target.battleActive()) return true;
            }
        }
        return false;
    }

    /** Records an ASSEMBLE staging watch so the alliance can immediately retake if the target city falls. */
    public void recordRetakeWatch(long allianceId, String stagingCityId, String targetCityId) {
        pendingRetakes.computeIfAbsent(allianceId, k -> new java.util.concurrent.ConcurrentHashMap<>())
                .put(targetCityId, new RetakeWatch(stagingCityId, targetCityId, clock.instant().plus(RETAKE_WATCH_TTL)));
    }

    private String tryIssueRetake(AllianceService.Group g, List<AllianceService.Order> active,
                                  WorldService.WorldDto map, List<CityArmy> movements,
                                  Map<String, List<String>> adj, Map<String, Integer> cityCounts,
                                  Map<String, Integer> rawScores, Map<String, List<CityArmy>> visibleCache,
                                  Map<String, WorldService.CityDto> cityById) {
        var watches = pendingRetakes.get(g.id());
        if (watches == null || watches.isEmpty()) return null;
        long activeAttacks = active.stream().filter(o -> o.kind().equals("ATTACK")).count();
        if (activeAttacks >= MAX_CONCURRENT_ATTACK_ORDERS) return null;
        Set<String> activeAttackCities = new HashSet<>();
        for (var o : active) {
            if (o.kind().equals("ATTACK")) activeAttackCities.add(o.cityId());
        }
        Instant now = clock.instant();
        var balance = balances.current();
        var combat = balance.combat().settings();
        var travelSeconds = balance.rules().travelSecondsPerRoute();
        Set<String> humans = null;
        List<CityArmy> ownArmies = null;
        for (var it = watches.entrySet().iterator(); it.hasNext(); ) {
            var w = it.next().getValue();
            if (!now.isBefore(w.expiresAt())) {
                it.remove();
                continue;
            }
            var target = cityById.get(w.targetCityId());
            if (target == null || g.countryId().equals(target.countryId()) || target.battleActive()) continue;
            if (activeAttackCities.contains(target.id())) {
                it.remove();
                continue;
            }
            if (ownArmies == null) {
                ownArmies = allBotArmies(g.id()).stream().filter(a -> a.arrivesAt == null).toList();
            }
            Set<String> ownIds = new HashSet<>();
            for (CityArmy a : ownArmies) ownIds.add(a.id);
            List<CityArmy> defenders = visibleCache.computeIfAbsent(target.id(), armies::visibleAt);
            List<CityArmy> staged = ownArmies.stream()
                    .filter(a -> w.stagingCityId().equals(a.cityId))
                    .toList();
            int participants = staged.size() + defenders.size();
            double available = 0;
            int maxLeg = 0;
            for (CityArmy a : staged) {
                long count = a.slots.stream().mapToLong(CityArmy.Slot::count).sum();
                if (count >= MIN_SOLDIERS && a.food >= requiredFood(a, participants)) {
                    available += effective(a, defenders, combat);
                    maxLeg = Math.max(maxLeg, travelSeconds.get(a.type) + 10);
                }
            }
            if (humans == null) humans = humanUserIds(g.countryId());
            available += friendlySupportStrength(g.countryId(), target.id(), defenders, movements, adj, cityById,
                    humans, ownIds, visibleCache, combat);
            double defStrength = defendingStrength(defenders, defenses.status(target.id()), combat);
            double bar = attackBar(g.countryId(), target.countryId(), cityCounts, rawScores);
            if (available >= defStrength * bar && maxLeg > 0) {
                alliances.issue(g.leaderId(), g.id(), new AllianceService.Request(
                        "ATTACK", target.id(), now.plusSeconds(Math.max(120, maxLeg + 60)), 4));
                it.remove();
                return "Issued Priority 4 retake ATTACK on " + target.id() + " from " + w.stagingCityId() + ".";
            }
        }
        return null;
    }

    /**
     * Fast reactive defense & retake check (runs independently of 30-min offensive planning clock).
     * Never cancels an active ATTACK order; opens up to MAX_CONCURRENT_DEFENSE_ORDERS Priority 5
     * DEFEND (immediate) or ASSEMBLE (regroup at safest adjacent friendly city to retake) orders,
     * and launches up to 1 Priority 4 retake ATTACK when a watched city falls.
     */
    private String reactToThreats(AllianceService.Group g, WorldService.WorldDto map, List<CityArmy> movements,
                                  Map<String, List<String>> adj, Map<String, Integer> cityCounts,
                                  Map<String, Integer> rawScores, Map<String, List<CityArmy>> visibleCache) {
        var active = alliances.orders(g.id()).stream().filter(o -> o.status().equals("ACTIVE")).toList();
        Map<String, WorldService.CityDto> cityById = new HashMap<>(map.cities().size() * 2);
        Set<String> friendlyCities = new HashSet<>();
        for (var c : map.cities()) {
            cityById.put(c.id(), c);
            if (g.countryId().equals(c.countryId()) && !c.battleActive()) friendlyCities.add(c.id());
        }
        String retake = tryIssueRetake(g, active, map, movements, adj, cityCounts, rawScores, visibleCache, cityById);
        if (retake != null) return retake;

        long activeDefenses = active.stream().filter(o -> o.kind().equals("DEFEND") || o.kind().equals("ASSEMBLE")).count();
        if (activeDefenses >= MAX_CONCURRENT_DEFENSE_ORDERS) return null;
        Set<String> coveredCities = new HashSet<>();
        Set<String> coveredAssembleCities = new HashSet<>();
        for (var o : active) {
            if (o.kind().equals("DEFEND") || o.kind().equals("ASSEMBLE")) coveredCities.add(o.cityId());
            if (o.kind().equals("ASSEMBLE")) coveredAssembleCities.add(o.cityId());
        }
        Map<String, List<CityArmy>> incomingByCity = new HashMap<>();
        for (var m : movements) {
            if (m.destinationCityId != null && !g.countryId().equals(m.countryId)) {
                incomingByCity.computeIfAbsent(m.destinationCityId, k -> new ArrayList<>()).add(m);
            }
        }
        var threatened = map.cities().stream()
                .filter(c -> g.countryId().equals(c.countryId()) && !coveredCities.contains(c.id())
                        && (c.battleActive() || incomingByCity.containsKey(c.id())))
                .sorted(Comparator.comparingDouble(WorldService.CityDto::multiplier).reversed()
                        .thenComparing(WorldService.CityDto::battleActive, Comparator.reverseOrder()))
                .toList();
        if (threatened.isEmpty()) return null;

        Set<String> busy = new HashSet<>(jdbc.queryForList(
                "SELECT a.army_id::text FROM alliance_assignment a JOIN alliance_order o ON o.id=a.order_id "
                        + "JOIN alliance_member m ON m.user_id=a.user_id "
                        + "WHERE m.alliance_id=? AND o.status='ACTIVE' AND a.status IN ('PLANNED','MOVING','ARRIVED')",
                String.class, g.id()));
        List<CityArmy> force = allBotArmies(g.id()).stream()
                .filter(a -> a.arrivesAt == null && !busy.contains(a.id)).toList();
        if (force.isEmpty()) return null;

        var balance = balances.current();
        var combat = balance.combat().settings();
        var travelSeconds = balance.rules().travelSecondsPerRoute();
        Instant now = clock.instant();
        for (var city : threatened) {
            Map<String, String> nextHop = reversePaths(adj, friendlyCities, city.id());
            List<CityArmy> attackers = new ArrayList<>();
            visibleCache.computeIfAbsent(city.id(), armies::visibleAt).stream()
                    .filter(a -> !g.countryId().equals(a.countryId)).forEach(attackers::add);
            attackers.addAll(incomingByCity.getOrDefault(city.id(), List.of()));
            Instant earliestEnemy = incomingByCity.getOrDefault(city.id(), List.of()).stream()
                    .map(a -> a.arrivesAt).filter(Objects::nonNull).min(Instant::compareTo).orElse(null);
            double attackerStr = attackers.stream().mapToDouble(a -> strength(a, combat)).sum();
            double readyStr = 0;
            int maxSeconds = 0;
            for (CityArmy a : force) {
                if (!friendlyCities.contains(a.cityId) || !nextHop.containsKey(a.cityId)) continue;
                long count = a.slots.stream().mapToLong(CityArmy.Slot::count).sum();
                if (count < MIN_SOLDIERS || a.food < requiredFood(a, attackers.size() + 1)) continue;
                int hops = routeLength(nextHop, a.cityId, city.id()) - 1;
                if (hops < 0) continue;
                int eta = hops * (travelSeconds.get(a.type) + 10);
                if (earliestEnemy == null || !now.plusSeconds(eta).isAfter(earliestEnemy.plusSeconds(30))) {
                    readyStr += effective(a, attackers, combat);
                    maxSeconds = Math.max(maxSeconds, eta);
                }
            }
            boolean immediateDefend = readyStr > 0
                    && (attackerStr <= 0 || readyStr >= attackerStr * IMMEDIATE_DEFEND_RATIO
                    || (city.battleActive() && city.multiplier() >= 1.5));
            if (immediateDefend) {
                alliances.issue(g.leaderId(), g.id(), new AllianceService.Request(
                        "DEFEND", city.id(), now.plusSeconds(Math.max(120, maxSeconds + 60)), 5));
                return "Issued concurrent DEFEND order for " + city.id() + ".";
            }
            // Branch B: group up at the safest adjacent friendly city to concentrate and retake.
            List<String> neighbors = adj.getOrDefault(city.id(), List.of());
            if (neighbors.stream().anyMatch(coveredAssembleCities::contains)) continue;
            String staging = neighbors.stream()
                    .filter(n -> friendlyCities.contains(n) && !coveredCities.contains(n) && !incomingByCity.containsKey(n))
                    .max(Comparator.comparingInt(n -> adj.getOrDefault(n, List.of()).size()))
                    .orElse(null);
            if (staging != null) {
                Map<String, String> stageHop = reversePaths(adj, friendlyCities, staging);
                int stageSeconds = 0;
                boolean anyStage = false;
                for (CityArmy a : force) {
                    if (!friendlyCities.contains(a.cityId) || !stageHop.containsKey(a.cityId)) continue;
                    long count = a.slots.stream().mapToLong(CityArmy.Slot::count).sum();
                    if (count < MIN_SOLDIERS || a.food < requiredFood(a, 1)) continue;
                    int hops = routeLength(stageHop, a.cityId, staging) - 1;
                    if (hops >= 0) {
                        anyStage = true;
                        stageSeconds = Math.max(stageSeconds, hops * (travelSeconds.get(a.type) + 10));
                    }
                }
                if (anyStage) {
                    alliances.issue(g.leaderId(), g.id(), new AllianceService.Request(
                            "ASSEMBLE", staging, now.plusSeconds(Math.max(120, stageSeconds + 60)), 5));
                    recordRetakeWatch(g.id(), staging, city.id());
                    return "Issued concurrent ASSEMBLE order at " + staging + " to regroup and retake " + city.id() + ".";
                }
            }
        }
        return null;
    }

    private String plan(AllianceService.Group g) {
        List<CityArmy> force = allBotArmies(g.id()).stream().filter(a -> a.arrivesAt == null).toList();
        if (force.isEmpty()) return "Wait: no idle AI armies available.";
        var map = world.world();
        var movements = armies.publicMovements();
        var balance = balances.current();
        var combat = balance.combat().settings();
        var travelSeconds = balance.rules().travelSecondsPerRoute();
        Map<String, Integer> cityCounts = cityCounts(map);
        Map<String, Integer> rawScores = relations.rawScoresSnapshot();
        Set<String> humans = humanUserIds(g.countryId());
        Set<String> ownIds = new HashSet<>();
        for (CityArmy a : force) ownIds.add(a.id);
        Map<String, List<CityArmy>> visibleCache = new HashMap<>();
        Map<String, WorldService.CityDto> cityById = new HashMap<>(map.cities().size() * 2);
        Set<String> friendlyCities = new HashSet<>();
        for (var c : map.cities()) {
            cityById.put(c.id(), c);
            if (g.countryId().equals(c.countryId()) && !c.battleActive()) friendlyCities.add(c.id());
        }
        // Reinforce publicly threatened friendly cities before expanding.
        boolean hasActiveDefense = alliances.orders(g.id()).stream()
                .anyMatch(o -> o.status().equals("ACTIVE") && (o.kind().equals("DEFEND") || o.kind().equals("ASSEMBLE")));
        var threatened = hasActiveDefense ? Optional.<WorldService.CityDto>empty()
                : map.cities().stream().filter(c -> g.countryId().equals(c.countryId()) && (c.battleActive()
                        || movements.stream().anyMatch(a -> c.id().equals(a.destinationCityId) && !g.countryId().equals(a.countryId))))
                .max(Comparator.comparingDouble(WorldService.CityDto::multiplier));
        Map<String, List<String>> adj = adjacency(map);
        Set<String> borderCities = new HashSet<>();
        for (var r : map.routes()) {
            if (friendlyCities.contains(r.from())) borderCities.add(r.to());
            if (friendlyCities.contains(r.to())) borderCities.add(r.from());
        }
        record TargetCandidate(WorldService.CityDto city, double rankScore, double defenderStrength, Map<String, String> nextHop) {}
        WorldService.CityDto target;
        Map<String, String> targetNextHop;
        if (threatened.isPresent()) {
            target = threatened.get();
            targetNextHop = reversePaths(adj, friendlyCities, target.id());
        } else {
            TargetCandidate best = null;
            for (var c : map.cities()) {
                if (g.countryId().equals(c.countryId()) || c.battleActive() || !borderCities.contains(c.id())) continue;
                Map<String, String> nextHop = reversePaths(adj, friendlyCities, c.id());
                int minHops = Integer.MAX_VALUE;
                for (CityArmy a : force) {
                    if (nextHop.containsKey(a.cityId)) {
                        int h = routeLength(nextHop, a.cityId, c.id()) - 1;
                        if (h >= 0) minHops = Math.min(minHops, h);
                    }
                }
                if (minHops == Integer.MAX_VALUE) continue;
                var defenders = visibleCache.computeIfAbsent(c.id(), armies::visibleAt);
                int participants = force.size() + defenders.size();
                double available = 0;
                for (CityArmy a : force) {
                    if (!friendlyCities.contains(a.cityId) || !nextHop.containsKey(a.cityId)) continue;
                    long count = a.slots.stream().mapToLong(CityArmy.Slot::count).sum();
                    if (count >= MIN_SOLDIERS && a.food >= requiredFood(a, participants)) {
                        available += effective(a, defenders, combat);
                    }
                }
                // Include nearby/marching/stationed friendly humans & other friendly alliances (never moving humans).
                available += friendlySupportStrength(g.countryId(), c.id(), defenders, movements, adj, cityById, humans, ownIds, visibleCache, combat);
                double defStrength = defendingStrength(defenders, defenses.status(c.id()), combat);
                double bar = attackBar(g.countryId(), c.countryId(), cityCounts, rawScores);
                if (available < defStrength * bar) continue;
                double rawDef = defenders.stream().mapToDouble(a -> strength(a, combat)).sum();
                double advantage = defStrength > 0 ? Math.min(5.0, available / defStrength) : 5.0;
                double diplomacyBonus = 0;
                if (c.countryId() != null) {
                    int eff = relations.effectiveScore(g.countryId(), c.countryId(), cityCounts, rawScores);
                    String stance = CountryRelationService.stance(eff);
                    diplomacyBonus = "WAR".equals(stance) ? WAR_RANK_BONUS
                            : "HOSTILE".equals(stance) ? HOSTILE_RANK_BONUS
                            : "NEUTRAL".equals(stance) ? NEUTRAL_COUNTRY_RANK_BONUS
                            : FRIENDLY_RANK_PENALTY;
                    int targetCities = cityCounts.getOrDefault(c.countryId(), 0);
                    if (targetCities > 0 && targetCities <= 4) diplomacyBonus += WEAK_TARGET_RANK_BONUS;
                }
                double rankScore = c.multiplier() * 100.0 + diplomacyBonus + advantage * 10.0 - minHops * 5.0;
                if (best == null || rankScore > best.rankScore()
                        || (Double.compare(rankScore, best.rankScore()) == 0 && rawDef < best.defenderStrength())) {
                    best = new TargetCandidate(c, rankScore, rawDef, nextHop);
                }
            }
            if (best == null) return "Wait: no reachable objective.";
            target = best.city();
            targetNextHop = best.nextHop();
        }
        int maxSeconds = 0;
        for (CityArmy a : force) {
            int hops = routeLength(targetNextHop, a.cityId, target.id()) - 1;
            if (hops > 0) maxSeconds = Math.max(maxSeconds, hops * (travelSeconds.get(a.type) + 10));
        }
        int priority = threatened.isPresent() ? 5
                : target.multiplier() >= 1.5 ? 5
                : target.countryId() != null ? 4
                : 3;
        alliances.issue(g.leaderId(), g.id(), new AllianceService.Request(threatened.isPresent() ? "DEFEND" : "ATTACK", target.id(), clock.instant().plusSeconds(Math.max(120, maxSeconds + 60)), priority));
        return threatened.isPresent() ? "Issued a defensive objective."
                : target.countryId() != null ? "Issued an enemy-country attack objective."
                : "Issued a neutral-city attack objective.";
    }
    private record Candidate(CityArmy army,List<String> route,double score) { }
    private void assess(AllianceService.Group g, AllianceService.Order o, Map<String, WorldService.CityDto> cityById,
                        Map<String, List<String>> adj, Map<String, String> nextHop) {
        jdbc.update("UPDATE alliance_assignment a SET status='FAILED',reason='Army no longer exists.' WHERE a.order_id=? AND a.status IN ('PLANNED','MOVING','ARRIVED') AND NOT EXISTS(SELECT 1 FROM army WHERE id=a.army_id)", o.id());
        Map<Long, AiPersonality> personalities = botPersonalities(g.id());
        if (personalities.isEmpty()) return;
        Map<String, List<CityArmy>> visibleCache = new HashMap<>();
        List<CityArmy> targetVisible = visibleCache.computeIfAbsent(o.cityId(), armies::visibleAt);
        List<CityArmy> enemies = targetVisible.stream().filter(a -> !g.countryId().equals(a.countryId)).toList();
        var balance = balances.current();
        var combat = balance.combat().settings();
        var travelSeconds = balance.rules().travelSecondsPerRoute();
        double foodPerSoldier = new com.fourbanners.server.battle.BattleEngine.Settings().foodPerSoldier;
        double enemy = defendingStrength(enemies, defenses.status(o.cityId()), combat);
        var movements = armies.publicMovements();
        // Visible incoming hostile armies contribute uncertainty; counts are not inferred from private state.
        boolean incoming = movements.stream().anyMatch(a -> o.cityId().equals(a.destinationCityId) && !g.countryId().equals(a.countryId));
        var targetCity = cityById.get(o.cityId());
        String targetOwner = targetCity != null ? targetCity.countryId() : world.city(o.cityId()).countryId();
        Map<String, Integer> cityCounts = new HashMap<>();
        for (var c : cityById.values()) {
            if (c.countryId() != null) cityCounts.merge(c.countryId(), 1, Integer::sum);
        }
        Map<String, Integer> rawScores = o.kind().equals("ATTACK") && targetOwner != null ? relations.rawScoresSnapshot() : Map.of();
        int effectiveRelation = o.kind().equals("ATTACK") && targetOwner != null
                ? relations.effectiveScore(g.countryId(), targetOwner, cityCounts, rawScores) : 0;
        String stance = CountryRelationService.stance(effectiveRelation);
        double warBonus = o.kind().equals("ATTACK") && targetOwner != null && ("WAR".equals(stance) || "HOSTILE".equals(stance)) ? 10 : 0;

        Map<Long, List<CityArmy>> ownByBot = new LinkedHashMap<>();
        for (long bot : personalities.keySet()) ownByBot.put(bot, new ArrayList<>());
        Set<String> ownBotArmyIds = new HashSet<>();
        jdbc.query("SELECT a.user_id, a.state::text FROM army a JOIN alliance_member m ON m.user_id=a.user_id "
                + "JOIN game_user u ON u.id=a.user_id WHERE m.alliance_id=? AND u.is_bot ORDER BY a.user_id, a.id",
                rs -> {
                    CityArmy parsed = readArmy(rs.getString(2));
                    ownBotArmyIds.add(parsed.id);
                    ownByBot.computeIfAbsent(rs.getLong(1), k -> new ArrayList<>()).add(parsed);
                },
                g.id());
        Set<String> assignedToThisOrder = new HashSet<>();
        Set<String> activeInThisOrder = new HashSet<>();
        Map<Long, Integer> committedByBot = new HashMap<>();
        Map<Long, Integer> nonPlannedCommittedByBot = new HashMap<>();
        int[] existingActiveInOrder = {0};
        jdbc.query("SELECT army_id::text, user_id, status FROM alliance_assignment WHERE order_id=?",
                rs -> {
                    String armyId = rs.getString(1);
                    long userId = rs.getLong(2);
                    String st = rs.getString(3);
                    assignedToThisOrder.add(armyId);
                    if ("PLANNED".equals(st) || "MOVING".equals(st) || "ARRIVED".equals(st)) {
                        activeInThisOrder.add(armyId);
                        committedByBot.merge(userId, 1, Integer::sum);
                        existingActiveInOrder[0]++;
                        if (!"PLANNED".equals(st)) nonPlannedCommittedByBot.merge(userId, 1, Integer::sum);
                    }
                }, o.id());
        Set<String> busyInAnyActiveOrder = new HashSet<>(jdbc.queryForList(
                "SELECT a.army_id::text FROM alliance_assignment a JOIN alliance_order o ON o.id=a.order_id "
                        + "JOIN alliance_member m ON m.user_id=a.user_id "
                        + "WHERE m.alliance_id=? AND o.status='ACTIVE' AND a.status IN ('PLANNED','MOVING','ARRIVED')",
                String.class, g.id()));
        Instant now = clock.instant();
        Instant deadline = o.kind().equals("ATTACK") ? o.arriveAt() : o.expiresAt();
        Map<Long, List<Candidate>> chosen = new LinkedHashMap<>();
        Map<Long, Integer> totals = new HashMap<>();
        for (var entry : personalities.entrySet()) {
            long bot = entry.getKey();
            AiPersonality personality = entry.getValue();
            var own = ownByBot.getOrDefault(bot, List.of());
            totals.put(bot, own.size());
            int quota = Math.min(own.size(), Math.max(1, (int) Math.ceil(own.size() * (.35 + .12 * o.priority()) * personality.cooperation)));
            List<Candidate> eligible = new ArrayList<>();
            for (CityArmy a : own) {
                var armyCity = cityById.get(a.cityId);
                if (a.arrivesAt != null || armyCity == null || armyCity.battleActive()) continue;
                if (assignedToThisOrder.contains(a.id) || busyInAnyActiveOrder.contains(a.id)) continue;
                long count = a.slots.stream().mapToLong(CityArmy.Slot::count).sum();
                double attackFood = count * foodPerSoldier;
                if (count < MIN_SOLDIERS || a.food < requiredFood(a, enemies.size() + 1)) continue;
                var route = buildRoute(nextHop, a.cityId, o.cityId());
                if (route.isEmpty() || now.plusSeconds((long) (route.size() - 1) * (travelSeconds.get(a.type) + 10)).isAfter(deadline)) continue;
                double readiness = Math.min(1, a.food / (attackFood * 10));
                double score = 40 + o.priority() * 10 + readiness * 20 - Math.max(0, route.size() - 2) * 5
                        + warBonus + (personality.cooperation - 1) * 10 - (personality.caution - 1) * 30;
                if (score >= 60) eligible.add(new Candidate(a, route, score));
            }
            eligible.sort(Comparator.comparingDouble((Candidate c) -> strength(c.army(), combat)).reversed());
            int already = committedByBot.getOrDefault(bot, 0);
            chosen.put(bot, eligible.stream().limit(Math.max(0, quota - already)).toList());
        }
        int participants = enemies.size() + chosen.values().stream().mapToInt(List::size).sum() + existingActiveInOrder[0];
        chosen.replaceAll((bot, candidates) -> candidates.stream().filter(c -> c.army().food >= requiredFood(c.army(), participants)).toList());
        double contribution = chosen.values().stream().flatMap(List::stream).mapToDouble(c -> effective(c.army(), enemies, combat)).sum();
        // Count existing commitments, so a later review never treats allies already on the road as absent.
        for (var own : ownByBot.values()) {
            for (CityArmy a : own) {
                if (activeInThisOrder.contains(a.id)) contribution += effective(a, enemies, combat);
            }
        }
        // Count friendly human armies (stationed, marching, or adjacent/near) and other friendly alliances.
        if (o.kind().equals("ATTACK")) {
            Set<String> humans = humanUserIds(g.countryId());
            contribution += friendlySupportStrength(g.countryId(), o.cityId(), enemies, movements, adj, cityById,
                    humans, ownBotArmyIds, visibleCache, combat);
        }
        double bar = attackBar(g.countryId(), targetOwner, cityCounts, rawScores);
        boolean safe = !o.kind().equals("ATTACK") || contribution >= enemy * bar * (incoming ? INCOMING_HOSTILE_MARGIN : 1);
        if (!safe) jdbc.update("UPDATE alliance_assignment SET status='CANCELLED',reason='Visible defenders now outweigh the coalition.' WHERE order_id=? AND status='PLANNED'", o.id());
        List<Object[]> assignmentRows = new ArrayList<>();
        List<Object[]> responseRows = new ArrayList<>();
        for (var entry : chosen.entrySet()) {
            long bot = entry.getKey();
            List<Candidate> added = safe ? entry.getValue() : List.of();
            for (Candidate c : added) {
                assignmentRows.add(new Object[]{o.id(), bot, c.army().id, json(c.route())});
            }
            int committed = safe
                    ? committedByBot.getOrDefault(bot, 0) + added.size()
                    : nonPlannedCommittedByBot.getOrDefault(bot, 0);
            String status = committed == 0 ? "DECLINED" : committed < totals.get(bot) ? "PARTIAL" : "ACCEPTED";
            String reason = !safe ? "Visible defenders outweigh the coalition; continue training and production."
                    : committed == 0 ? "No idle army with 500 soldiers, sufficient food (10 rounds; 15 for large battles) and a reachable deadline."
                    : status.equals("PARTIAL") ? "Contribute ready armies; retain reserves or unavailable armies."
                    : "Ready armies committed to the shared objective.";
            double score = entry.getValue().stream().mapToDouble(Candidate::score).average().orElse(0);
            responseRows.add(new Object[]{o.id(), bot, status, reason, committed, totals.get(bot), score});
        }
        if (!assignmentRows.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO alliance_assignment(order_id,user_id,army_id,route) VALUES (?,?,?::uuid,?::jsonb) ON CONFLICT DO NOTHING", assignmentRows);
        }
        if (!responseRows.isEmpty()) {
            jdbc.batchUpdate("INSERT INTO alliance_response(order_id,user_id,status,reason,committed,available,score) VALUES (?,?,?,?,?,?,?) "
                    + "ON CONFLICT(order_id,user_id) DO UPDATE SET status=EXCLUDED.status,reason=EXCLUDED.reason,"
                    + "committed=EXCLUDED.committed,available=EXCLUDED.available,score=EXCLUDED.score "
                    + "WHERE alliance_response.status IS DISTINCT FROM EXCLUDED.status "
                    + "OR alliance_response.reason IS DISTINCT FROM EXCLUDED.reason "
                    + "OR alliance_response.committed IS DISTINCT FROM EXCLUDED.committed "
                    + "OR alliance_response.available IS DISTINCT FROM EXCLUDED.available "
                    + "OR alliance_response.score IS DISTINCT FROM EXCLUDED.score", responseRows);
        }
    }
    private void execute(AllianceService.Group g, AllianceService.Order o, Map<String, WorldService.CityDto> cityById, Map<String, String> nextHop) {
        var rows = jdbc.queryForList("SELECT id, user_id, army_id::text AS army_id, status, reason FROM alliance_assignment WHERE order_id=? AND status IN ('PLANNED','MOVING') ORDER BY id", o.id());
        if (rows.isEmpty()) return;
        Set<Long> botMembers = new HashSet<>(bots(g.id()));
        Map<String, CityArmy> armyById = new HashMap<>();
        for (CityArmy a : allBotArmies(g.id())) armyById.put(a.id, a);
        int visibleAtTarget = armies.visibleAt(o.cityId()).size();
        int activeAssignments = jdbc.queryForObject("SELECT count(*) FROM alliance_assignment WHERE order_id=? AND status IN ('PLANNED','MOVING','ARRIVED')", Integer.class, o.id());
        var travelSeconds = balances.current().rules().travelSecondsPerRoute();
        Instant now = clock.instant();
        List<Object[]> statusUpdates = new ArrayList<>();
        record PendingDispatch(long assignmentId, String curStatus, String curReason, CityArmyService.DispatchCommand command, String successReason) {}
        List<PendingDispatch> pendingDispatches = new ArrayList<>();
        for (var row : rows) {
            long id = ((Number) row.get("id")).longValue(), user = ((Number) row.get("user_id")).longValue();
            String armyId = row.get("army_id").toString();
            String curStatus = Objects.toString(row.get("status"), "");
            String curReason = Objects.toString(row.get("reason"), "");
            if (!botMembers.contains(user)) {
                queueUpdate(statusUpdates, id, curStatus, curReason, "CANCELLED", "Not an AI alliance member.");
                activeAssignments = Math.max(0, activeAssignments - 1);
                continue;
            }
            var a = armyById.get(armyId);
            if (a == null) {
                queueUpdate(statusUpdates, id, curStatus, curReason, "FAILED", "Army no longer exists.");
                activeAssignments = Math.max(0, activeAssignments - 1);
                continue;
            }
            if (a.arrivesAt != null) continue;
            if (a.cityId.equals(o.cityId())) {
                queueUpdate(statusUpdates, id, curStatus, curReason, "ARRIVED", "Reached objective; combat remains server-controlled.");
                continue;
            }
            long count = a.slots.stream().mapToLong(CityArmy.Slot::count).sum();
            if (count < MIN_SOLDIERS || a.food < requiredFood(a, visibleAtTarget + activeAssignments)) {
                queueUpdate(statusUpdates, id, curStatus, curReason, "FAILED", "Army no longer meets soldier or food requirements.");
                activeAssignments = Math.max(0, activeAssignments - 1);
                continue;
            }
            var armyCity = cityById.get(a.cityId);
            if (armyCity == null || armyCity.battleActive()) {
                queueUpdate(statusUpdates, id, curStatus, curReason, "FAILED", "Army entered combat; no retreat or forced movement.");
                activeAssignments = Math.max(0, activeAssignments - 1);
                continue;
            }
            var route = buildRoute(nextHop, a.cityId, o.cityId());
            if (route.size() < 2) {
                queueUpdate(statusUpdates, id, curStatus, curReason, "FAILED", "No route through friendly cities.");
                activeAssignments = Math.max(0, activeAssignments - 1);
                continue;
            }
            int legSeconds = travelSeconds.get(a.type);
            Instant departure = o.kind().equals("ATTACK") && route.size() == 2 ? o.arriveAt().minusSeconds(legSeconds) : now;
            if (departure.isAfter(now)) {
                queueUpdate(statusUpdates, id, curStatus, curReason, "PLANNED", "Waiting at staging city for the coordinated departure.");
                continue;
            }
            if (departure.isBefore(now.minusSeconds(3)) || now.plusSeconds((long) (route.size() - 1) * legSeconds).isAfter(o.kind().equals("ATTACK") ? o.arriveAt().plusSeconds(3) : o.expiresAt())) {
                queueUpdate(statusUpdates, id, curStatus, curReason, "FAILED", "Cannot meet the shared arrival deadline.");
                activeAssignments = Math.max(0, activeAssignments - 1);
                continue;
            }
            String next = route.get(1);
            String successReason = route.size() == 2
                    ? "Final leg scheduled for the shared arrival time."
                    : "Moving through friendly territory to the staging city.";
            pendingDispatches.add(new PendingDispatch(id, curStatus, curReason,
                    new CityArmyService.DispatchCommand(user, armyId, next, departure), successReason));
        }
        if (!pendingDispatches.isEmpty()) {
            var failures = armies.dispatchBatch(pendingDispatches.stream().map(PendingDispatch::command).toList());
            for (var p : pendingDispatches) {
                String failure = failures.get(p.command().armyId());
                if (failure != null) {
                    queueUpdate(statusUpdates, p.assignmentId(), p.curStatus(), p.curReason(), "FAILED", failure);
                } else {
                    queueUpdate(statusUpdates, p.assignmentId(), p.curStatus(), p.curReason(), "MOVING", p.successReason());
                }
            }
        }
        if (!statusUpdates.isEmpty()) {
            jdbc.batchUpdate("UPDATE alliance_assignment SET status=?,reason=? WHERE id=?", statusUpdates);
        }
    }
    private static void queueUpdate(List<Object[]> updates, long id, String curStatus, String curReason, String nextStatus, String nextReason) {
        if (!curStatus.equals(nextStatus) || !curReason.equals(nextReason)) {
            updates.add(new Object[]{nextStatus, nextReason, id});
        }
    }
    private void end(AllianceService.Order o,String status,String reason) {
        jdbc.update("UPDATE alliance_order SET status=?,reason=? WHERE id=?",status,reason,o.id());
        jdbc.update("UPDATE alliance_assignment SET status='CANCELLED',reason=? WHERE order_id=? AND status IN ('PLANNED','MOVING')",reason,o.id());
    }
    static Map<String, List<String>> adjacency(WorldService.WorldDto map) {
        Map<String, List<String>> adj = new HashMap<>(map.cities().size() * 2);
        for (var r : map.routes()) {
            adj.computeIfAbsent(r.from(), k -> new ArrayList<>()).add(r.to());
            adj.computeIfAbsent(r.to(), k -> new ArrayList<>()).add(r.from());
        }
        return adj;
    }
    /** Reverse BFS from target: shortest routes where only the final city may be hostile or in battle. */
    private static Map<String, String> reversePaths(Map<String, List<String>> adj, Set<String> friendly, String to) {
        Map<String, String> nextHop = new HashMap<>();
        ArrayDeque<String> q = new ArrayDeque<>();
        nextHop.put(to, null);
        q.add(to);
        while (!q.isEmpty()) {
            String cur = q.remove();
            for (String prev : adj.getOrDefault(cur, List.of())) {
                if (!nextHop.containsKey(prev)) {
                    nextHop.put(prev, cur);
                    if (friendly.contains(prev)) q.add(prev);
                }
            }
        }
        return nextHop;
    }
    private static List<String> buildRoute(Map<String, String> nextHop, String from, String to) {
        if (from == null || !nextHop.containsKey(from)) return List.of();
        List<String> route = new ArrayList<>();
        for (String cur = from; cur != null; cur = nextHop.get(cur)) {
            route.add(cur);
            if (cur.equals(to)) break;
        }
        return route;
    }
    private static int routeLength(Map<String, String> nextHop, String from, String to) {
        if (from == null || !nextHop.containsKey(from)) return 0;
        int len = 0;
        for (String cur = from; cur != null; cur = nextHop.get(cur)) {
            len++;
            if (cur.equals(to)) break;
        }
        return len;
    }
    private CityArmy readArmy(String json) {
        try { return mapper.readValue(json, CityArmy.class); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    static double strength(CityArmy a,com.fourbanners.server.battle.BattleEngine.Settings combat) {
        return a.slots.stream().mapToDouble(s->s.count()*Math.sqrt(combat.tierAttack[s.tier()-1]*combat.tierHp[s.tier()-1])*Math.max(.2,a.attack/combat.attackBaseline)).sum();
    }
    static double defendingStrength(List<CityArmy> armies,CityDefenseService.Status defense,com.fourbanners.server.battle.BattleEngine.Settings combat) {
        return armies.stream().mapToDouble(a->strength(a,combat)).sum()
                *Math.sqrt((1+defense.attackPercent()/100.0)*(1+defense.defensePercent()/100.0));
    }
    static double effective(CityArmy a,List<CityArmy> enemies,com.fourbanners.server.battle.BattleEngine.Settings combat) {
        String dominant=enemies.stream().max(Comparator.comparingDouble(v->strength(v,combat))).map(v->v.type).orElse("");
        boolean counter=(a.type.equals("INFANTRY")&&dominant.equals("ARCHER"))||(a.type.equals("ARCHER")&&dominant.equals("CAVALRY"))||(a.type.equals("CAVALRY")&&dominant.equals("INFANTRY"));
        return strength(a,combat)*(counter?1+combat.counterBonus:1);
    }
    private String json(Object value){try{return mapper.writeValueAsString(value);}catch(Exception e){throw new IllegalStateException(e);}}
}
