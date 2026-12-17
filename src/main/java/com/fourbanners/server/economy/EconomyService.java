package com.fourbanners.server.economy;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.balance.Balance;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.world.WorldService;

/**
 * Private economy commands. Each public method is one transaction: share-lock and read the
 * effective balance, lock the player's row, settle elapsed production and due jobs, validate,
 * mutate, settle again at the same instant (zero-duration jobs, waiting deliveries), save.
 * Validation failures throw before saving, so a rejected command spends nothing.
 *
 * <p>Build, train and transfer are timed jobs: all costs are charged when queued and the effect
 * is applied once at {@code finishesAt} by {@link Production#settle}. Durations and costs are
 * fixed at queue time; later balance publications do not change queued jobs.
 */
@Service
public class EconomyService {

    private static final double EPSILON = 1e-6;
    /** Bound on queued jobs per player (keeps the JSONB aggregate small). */
    static final int MAX_PENDING_JOBS = 200;

    private final PlayerStateStore store;
    private final BalanceService balances;
    private final WorldService world;
    private final Clock clock;
    private final org.springframework.jdbc.core.JdbcTemplate jdbc;
    private final HeroCatalog heroes;
    private volatile Map<String, List<String>> adjacency;

    public EconomyService(PlayerStateStore store, BalanceService balances, WorldService world, Clock clock,
                          org.springframework.jdbc.core.JdbcTemplate jdbc, HeroCatalog heroes) {
        this.store = store;
        this.balances = balances;
        this.world = world;
        this.clock = clock;
        this.jdbc = jdbc;
        this.heroes = heroes;
    }

    /** Builds the starting state for a brand-new account (the only time starter assets are granted). */
    public PlayerState newPlayerState(String homeCityId) {
        Balance b = balances.current();
        Instant now = clock.instant();
        PlayerState s = new PlayerState();
        Balance.Starter st = b.starter();
        // Today's daily money is granted at registration; later UTC days are granted on settlement.
        s.money = st.money() + b.dailyMoney(1);
        s.lastDailyDate = LocalDate.ofInstant(now, ZoneOffset.UTC);
        s.settledAt = now;
        PlayerState.Land land = newLand(b, homeCityId, now);
        land.wood += st.wood();
        land.iron += st.iron();
        land.food += st.food();
        for (Balance.StarterBuilding sb : st.buildings()) {
            land.buildings.add(new PlayerState.Building(sb.slot(), sb.type(), sb.level()));
        }
        s.lands.add(land);
        return s;
    }

    @Transactional
    public MeResponse me(long userId) {
        return mutate(userId, op -> {
        });
    }

    /** Projects settlement onto a detached aggregate without locking or saving gameplay state. */
    public MeResponse project(long userId) {
        Balance b = balances.current();
        PlayerStateStore.Locked ctx = store.loadDetached(userId);
        if (ctx == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PLAYER_NOT_FOUND", "No player state exists for this account.");
        }
        PlayerState detached = ctx.state();
        Instant now = clock.instant();
        Production.settle(detached, b, world.multipliers(), now);
        return toMe(ctx, detached, b, now);
    }

    public sealed interface BatchCommand {
        record EstablishLand(String cityId) implements BatchCommand { }
        record Build(String landId, Integer slot, String typeName) implements BatchCommand { }
        record Recruit(String cityId) implements BatchCommand { }
        record Train(String landId, String typeName, Integer tier, Integer count) implements BatchCommand { }
        record Invent(String landId, String typeName, Integer tier) implements BatchCommand { }
        record DismissLeader(String leaderId) implements BatchCommand { }
    }

    public record BatchResult(int succeeded, ApiException failure) { }

    /**
     * Executes a batch of pure-economy commands under a single player_state lock and write.
     * Each command validates before mutating state; on {@link ApiException}, prior succeeded
     * mutations are saved once and the failure is returned without executing remaining commands.
     */
    @Transactional
    public BatchResult executeBatch(long userId, List<BatchCommand> commands) {
        if (commands == null || commands.isEmpty()) return new BatchResult(0, null);
        Balance b = balances.current();
        PlayerStateStore.Locked ctx = store.lockAndLoad(userId);
        if (ctx == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PLAYER_NOT_FOUND", "No player state exists for this account.");
        }
        PlayerState s = ctx.state();
        Instant now = clock.instant();
        Production.settle(s, b, world.multipliers(), now);
        Op op = new Op(ctx, s, b, now);
        int succeeded = 0;
        ApiException failure = null;
        for (BatchCommand cmd : commands) {
            try {
                switch (cmd) {
                    case BatchCommand.EstablishLand c -> applyEstablishLand(op, c.cityId());
                    case BatchCommand.Build c -> applyBuild(op, c.landId(), c.slot(), c.typeName());
                    case BatchCommand.Recruit c -> applyRecruit(op, c.cityId());
                    case BatchCommand.Train c -> applyTrain(op, c.landId(), c.typeName(), c.tier(), c.count());
                    case BatchCommand.Invent c -> applyInvent(op, c.landId(), c.typeName(), c.tier());
                    case BatchCommand.DismissLeader c -> applyDismissLeader(op, userId, c.leaderId());
                }
                succeeded++;
            } catch (ApiException e) {
                failure = e;
                break;
            }
        }
        if (succeeded > 0) {
            Production.settle(s, b, world.multipliers(), now);
            store.save(userId, s);
        }
        return new BatchResult(succeeded, failure);
    }

    @Transactional
    public MeResponse establishLand(long userId, String cityId) {
        return mutate(userId, op -> applyEstablishLand(op, cityId));
    }

    private void applyEstablishLand(Op op, String cityId) {
        Balance b = op.balance();
        PlayerState s = op.state();
        WorldService.CityDto city = friendlyCity(op.ctx().countryId(), cityId);
        if (s.lands.size() >= b.maxLands()) {
            throw ApiException.conflict("LAND_LIMIT_REACHED", "You already own the maximum of " + b.maxLands() + " lands.");
        }
        for (PlayerState.Land l : s.lands) {
            if (l.cityId.equals(city.id())) {
                throw ApiException.conflict("LAND_ALREADY_IN_CITY", "You already own a land in this city.");
            }
        }
        spend(s, null, new Balance.Cost(b.landCost(), 0, 0, 0));
        s.lands.add(newLand(b, city.id(), op.now()));
    }

    /**
     * Queues construction (target level 1) or an upgrade. Different slots may build concurrently;
     * a slot with a pending job is rejected with {@code BUILD_IN_PROGRESS}. Duration is
     * {@code rules.buildingSecondsPerLevel x targetLevel}; cost is {@code cost x targetLevel}.
     */
    @Transactional
    public MeResponse build(long userId, String landId, Integer slot, String typeName) {
        return mutate(userId, op -> applyBuild(op, landId, slot, typeName));
    }

    private void applyBuild(Op op, String landId, Integer slot, String typeName) {
        Balance b = op.balance();
        PlayerState s = op.state();
        PlayerState.Land land = ownLand(s, landId);
        if (slot == null || slot < 0 || slot >= Balance.SLOTS) {
            throw ApiException.badRequest("INVALID_SLOT", "Slot must be an integer from 0 to " + (Balance.SLOTS - 1) + ".");
        }
        BuildingType type = BuildingType.parse(typeName);
        if (type == null) {
            throw ApiException.badRequest("INVALID_BUILDING_TYPE", "Unknown building type.");
        }
        for (PlayerState.Job j : s.jobs) {
            if (PlayerState.Job.BUILD.equals(j.kind) && land.id.equals(j.landId) && slot.equals(j.slot)) {
                throw ApiException.conflict("BUILD_IN_PROGRESS", "This slot already has construction in progress.");
            }
        }
        PlayerState.Building existing = land.buildingAt(slot);
        int targetLevel;
        if (existing == null) {
            targetLevel = 1;
        } else if (!existing.type.equals(type.name())) {
            throw ApiException.conflict("SLOT_OCCUPIED", "This slot already holds a different building.");
        } else if (existing.level >= b.maxLevel(type)) {
            throw ApiException.conflict("MAX_LEVEL_REACHED", "This building is already at the maximum level.");
        } else {
            targetLevel = existing.level + 1;
        }
        requireJobCapacity(s);
        Balance.Cost cost = b.building(type).cost().times(targetLevel);
        spend(s, land, cost);
        PlayerState.Job job = newJob(PlayerState.Job.BUILD, land.id, cost, op.now(),
                op.now().plusSeconds(b.rules().buildingSecondsPerLevel() * targetLevel));
        job.type = type.name();
        job.slot = slot;
        job.targetLevel = targetLevel;
        s.jobs.add(job);
    }

    @Transactional
    public MeResponse recruit(long userId, String cityId) {
        return mutate(userId, op -> applyRecruit(op, cityId));
    }

    private void applyRecruit(Op op, String cityId) {
        Balance b = op.balance();
        PlayerState s = op.state();
        WorldService.CityDto city = friendlyCity(op.ctx().countryId(), cityId);
        if (s.leaders.size() >= b.maxLeaders()) {
            throw ApiException.conflict("LEADER_LIMIT_REACHED", "You already have the maximum of " + b.maxLeaders() + " leaders.");
        }
        Instant now = op.now();
        if (s.recruitAvailableAt != null && now.isBefore(s.recruitAvailableAt)) {
            throw ApiException.conflict("RECRUIT_COOLDOWN", "Recruitment is on cooldown until " + s.recruitAvailableAt + ".");
        }
        spend(s, null, new Balance.Cost(b.recruitCost(), 0, 0, 0));
        var leader=LeaderGenerator.roll(b, ThreadLocalRandom.current(), now, city.id());
        heroes.apply(leader,ThreadLocalRandom.current());
        s.leaders.add(leader);
        s.recruitAvailableAt = now.plusSeconds(b.recruitCooldownSeconds());
    }

    /**
     * Queues a training batch. Batches of the same troop type on the same land run one after
     * another. Barracks level only sets training speed: each batch takes
     * {@code trainingSecondsPerSoldier x count x tier factor / barracks level}. Tiers 2 and above
     * must be invented at the land's technology building first; tiers 3 and above additionally
     * require a maximum-level barracks.
     */
    @Transactional
    public MeResponse train(long userId, String landId, String typeName, Integer tier, Integer count) {
        return mutate(userId, op -> applyTrain(op, landId, typeName, tier, count));
    }

    private void applyTrain(Op op, String landId, String typeName, Integer tier, Integer count) {
        Balance b = op.balance();
        PlayerState s = op.state();
        PlayerState.Land land = ownLand(s, landId);
        UnitType type = UnitType.parse(typeName);
        if (type == null) {
            throw ApiException.badRequest("INVALID_UNIT_TYPE", "Unknown unit type.");
        }
        if (tier == null || tier < 1 || tier > Balance.TIERS) {
            throw ApiException.badRequest("INVALID_TIER", "Tier must be an integer from 1 to " + Balance.TIERS + ".");
        }
        if (count == null || count < 1 || count > 1000) {
            throw ApiException.badRequest("INVALID_COUNT", "Count must be an integer from 1 to 1000.");
        }
        int barracks = 0;
        for (PlayerState.Building bl : land.buildings) {
            if (bl.type.equals(type.building().name())) {
                barracks = Math.max(barracks, bl.level);
            }
        }
        if (barracks == 0) {
            throw ApiException.conflict("BARRACKS_REQUIRED", "This land needs a " + type.building() + " to train " + type + ".");
        }
        int eliteTier = Math.min(3, Balance.TIERS);
        if (tier >= eliteTier && barracks < b.rules().militaryMaxLevel()) {
            throw ApiException.conflict("BARRACKS_MAX_LEVEL_REQUIRED",
                    "Tier " + tier + " requires a " + type.building() + " of level " + b.rules().militaryMaxLevel() + ".");
        }
        if (!land.hasInvented(type.name(), tier)) {
            throw ApiException.conflict("INVENTION_REQUIRED",
                    "Tier " + tier + " " + type + " must be invented at the technology building before it can be trained.");
        }
        requireJobCapacity(s);
        Balance.Cost cost = b.unitCost(type, tier).times(count);
        spend(s, land, cost);
        Instant start = op.now();
        for (PlayerState.Job j : s.jobs) {
            if (PlayerState.Job.TRAIN.equals(j.kind) && land.id.equals(j.landId) && type.name().equals(j.type)
                    && j.finishesAt.isAfter(start)) {
                start = j.finishesAt;
            }
        }
        long seconds = b.rules().trainingSecondsPerSoldier() * count * b.trainingTimeFactor(tier);
        seconds = (seconds + barracks - 1) / barracks;
        PlayerState.Job job = newJob(PlayerState.Job.TRAIN, land.id, cost, start, start.plusSeconds(seconds));
        job.type = type.name();
        job.tier = tier;
        job.count = count;
        s.jobs.add(job);
    }

    /**
     * Queues the invention of one soldier tier (tiers 2 and above). Requires a technology building
     * on the land; one invention per type and tier may run at a time. Duration is the balance's
     * invention seconds for the tier divided by the technology building's level.
     */
    @Transactional
    public MeResponse invent(long userId, String landId, String typeName, Integer tier) {
        return mutate(userId, op -> applyInvent(op, landId, typeName, tier));
    }

    private void applyInvent(Op op, String landId, String typeName, Integer tier) {
        Balance b = op.balance();
        PlayerState s = op.state();
        PlayerState.Land land = ownLand(s, landId);
        UnitType type = UnitType.parse(typeName);
        if (type == null) {
            throw ApiException.badRequest("INVALID_UNIT_TYPE", "Unknown unit type.");
        }
        if (tier == null || tier < 2 || tier > Balance.TIERS) {
            throw ApiException.badRequest("INVALID_TIER", "Tier must be an integer from 2 to " + Balance.TIERS + ".");
        }
        if (land.hasInvented(type.name(), tier)) {
            throw ApiException.conflict("ALREADY_INVENTED", "Tier " + tier + " " + type + " is already invented on this land.");
        }
        int technology = 0;
        for (PlayerState.Building bl : land.buildings) {
            if (bl.type.equals(BuildingType.TECHNOLOGY.name())) {
                technology = Math.max(technology, bl.level);
            }
        }
        if (technology == 0) {
            throw ApiException.conflict("TECHNOLOGY_REQUIRED", "This land needs a TECHNOLOGY building to invent soldier tiers.");
        }
        for (PlayerState.Job j : s.jobs) {
            if (PlayerState.Job.INVENT.equals(j.kind) && land.id.equals(j.landId)
                    && type.name().equals(j.type) && tier.equals(j.tier)) {
                throw ApiException.conflict("INVENTION_IN_PROGRESS", "This invention is already in progress.");
            }
        }
        requireJobCapacity(s);
        Balance.InventionTier def = b.invention().tier(tier);
        spend(s, land, def.cost());
        long seconds = (def.seconds() + technology - 1) / technology;
        PlayerState.Job job = newJob(PlayerState.Job.INVENT, land.id, def.cost(), op.now(), op.now().plusSeconds(seconds));
        job.type = type.name();
        job.tier = tier;
        s.jobs.add(job);
    }

    /**
     * Ships supplies between two distinct owned lands in friendly cities. Charges the supplies and
     * a fee of {@code ceil(total x rules.transferMoneyPerResource)} money up front; arrival is after
     * {@code shortest route hops x rules.transferSecondsPerRoute}. A delivery that does not fit
     * waits ({@code WAITING_STORAGE}) instead of discarding anything.
     */
    @Transactional
    public MeResponse transfer(long userId, String sourceId, String targetId, Integer wood, Integer iron, Integer food) {
        return mutate(userId, op -> {
            Balance b = op.balance();
            PlayerState s = op.state();
            PlayerState.Land source = ownLand(s, sourceId);
            PlayerState.Land target = ownLand(s, targetId);
            friendlyCity(op.ctx().countryId(), source.cityId);
            friendlyCity(op.ctx().countryId(), target.cityId);
            if (source == target || wood == null || iron == null || food == null
                    || wood < 0 || iron < 0 || food < 0 || wood > 1_000_000 || iron > 1_000_000 || food > 1_000_000
                    || (long) wood + iron + food == 0) {
                throw ApiException.badRequest("INVALID_TRANSFER", "Choose another owned land and positive whole-number supplies.");
            }
            long cap = Production.capacity(target, b);
            if (wood > cap || iron > cap || food > cap) {
                throw ApiException.conflict("STORAGE_FULL", "A shipment cannot exceed the destination's warehouse capacity.");
            }
            int hops = hops(source.cityId, target.cityId);
            if (hops < 0) {
                throw ApiException.conflict("NO_ROUTE", "No route connects these cities.");
            }
            requireJobCapacity(s);
            long total = (long) wood + iron + food;
            long fee = BigDecimal.valueOf(b.rules().transferMoneyPerResource()).multiply(BigDecimal.valueOf(total))
                    .setScale(0, RoundingMode.CEILING).longValueExact();
            spend(s, source, new Balance.Cost(fee, wood, iron, food));
            PlayerState.Job job = newJob(PlayerState.Job.TRANSFER, source.id, new Balance.Cost(fee, wood, iron, food),
                    op.now(), op.now().plusSeconds(hops * b.rules().transferSecondsPerRoute()));
            job.targetLandId = target.id;
            s.jobs.add(job);
        });
    }

    // --- helpers -------------------------------------------------------------------------

    @Transactional
    public MeResponse dismissLeader(long userId, String leaderId) {
        return mutate(userId, op -> applyDismissLeader(op, userId, leaderId));
    }

    private void applyDismissLeader(Op op, long userId, String leaderId) {
        if (jdbc.queryForObject("SELECT count(*) FROM army WHERE user_id=? AND leader_id=?",Integer.class,userId,leaderId)>0)
            throw ApiException.conflict("LEADER_DEPLOYED","Disband the leader's army before dismissing them.");
        if (!op.state().leaders.removeIf(l -> l.id.equals(leaderId)))
            throw ApiException.notFound("LEADER_NOT_FOUND","Leader not found.");
    }

    @Transactional
    public MeResponse abandonLand(long userId, String landId) {
        balances.current();
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(1178752084)::text",String.class);
        return mutate(userId, op -> {
            var land=ownLand(op.state(),landId);
            if (jdbc.queryForObject("SELECT count(*) FROM battle WHERE city_id=? AND status='RUNNING'",Integer.class,land.cityId)>0)
                throw ApiException.conflict("CITY_IN_BATTLE","Cannot abandon land during battle.");
            if (land.soldiers.stream().anyMatch(s->s.count>0) || op.state().jobs.stream().anyMatch(j->landId.equals(j.landId)||landId.equals(j.targetLandId)))
                throw ApiException.conflict("LAND_IN_USE","Remove reserve soldiers and finish all jobs and transfers first.");
            op.state().lands.remove(land);
        });
    }

    /** Everything a command needs, read under the locks of one transaction. */
    private record Op(PlayerStateStore.Locked ctx, PlayerState state, Balance balance, Instant now) {
    }

    private interface Mutation {
        void apply(Op op);
    }

    private MeResponse mutate(long userId, Mutation m) {
        // Lock order: balance row (shared) first, then the player row.
        Balance b = balances.current();
        PlayerStateStore.Locked ctx = store.lockAndLoad(userId);
        if (ctx == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PLAYER_NOT_FOUND", "No player state exists for this account.");
        }
        PlayerState s = ctx.state();
        Instant now = clock.instant();
        Production.settle(s, b, world.multipliers(), now);
        m.apply(new Op(ctx, s, b, now));
        Production.settle(s, b, world.multipliers(), now);
        store.save(userId, s);
        return toMe(ctx, s, b, now);
    }

    private static void requireJobCapacity(PlayerState s) {
        if (s.jobs.size() >= MAX_PENDING_JOBS) {
            throw ApiException.conflict("JOB_LIMIT_REACHED", "Too many pending jobs; wait for some to finish.");
        }
    }

    private static PlayerState.Job newJob(String kind, String landId, Balance.Cost cost, Instant start, Instant finish) {
        PlayerState.Job j = new PlayerState.Job();
        j.id = UUID.randomUUID().toString();
        j.kind = kind;
        j.landId = landId;
        j.wood = cost.wood();
        j.iron = cost.iron();
        j.food = cost.food();
        j.moneyCost = cost.money();
        j.startedAt = start;
        j.finishesAt = finish;
        j.status = PlayerState.Job.PENDING;
        return j;
    }

    /** Shortest hop count between two cities over the static route graph, or -1 if unreachable. */
    int hops(String from, String to) {
        if (from.equals(to)) {
            return 0;
        }
        Map<String, List<String>> adj = adjacency();
        Map<String, Integer> dist = new HashMap<>();
        Deque<String> queue = new ArrayDeque<>();
        dist.put(from, 0);
        queue.add(from);
        while (!queue.isEmpty()) {
            String c = queue.poll();
            int d = dist.get(c);
            for (String n : adj.getOrDefault(c, List.of())) {
                if (dist.putIfAbsent(n, d + 1) == null) {
                    if (n.equals(to)) {
                        return d + 1;
                    }
                    queue.add(n);
                }
            }
        }
        return -1;
    }

    /** Called under the season maintenance barrier after the new world is committed. */
    public void clearRouteCache() { adjacency=null; }

    private Map<String, List<String>> adjacency() {
        Map<String, List<String>> adj = adjacency;
        if (adj == null) {
            Map<String, List<String>> m = new HashMap<>();
            for (WorldService.RouteDto r : world.routes()) {
                m.computeIfAbsent(r.from(), k -> new ArrayList<>()).add(r.to());
                m.computeIfAbsent(r.to(), k -> new ArrayList<>()).add(r.from());
            }
            adj = Collections.unmodifiableMap(m);
            adjacency = adj;
        }
        return adj;
    }

    private WorldService.CityDto friendlyCity(String countryId, String cityId) {
        WorldService.CityDto city = world.city(cityId);
        if (city == null) {
            throw ApiException.notFound("CITY_NOT_FOUND", "City not found.");
        }
        if (!countryId.equals(city.countryId())) {
            throw ApiException.conflict("CITY_NOT_FRIENDLY", "This city is not owned by your country.");
        }
        return city;
    }

    /** Foreign and nonexistent lands are indistinguishable to the caller. */
    private static PlayerState.Land ownLand(PlayerState s, String landId) {
        for (PlayerState.Land l : s.lands) {
            if (l.id.equals(landId)) {
                return l;
            }
        }
        throw ApiException.notFound("LAND_NOT_FOUND", "Land not found among your lands.");
    }

    private static void spend(PlayerState s, PlayerState.Land landOrNull, Balance.Cost cost) {
        PlayerState.Land land = landOrNull != null ? landOrNull : new PlayerState.Land();
        if (lacks(s.money, cost.money()) || lacks(land.wood, cost.wood()) || lacks(land.iron, cost.iron())
                || lacks(land.food, cost.food())) {
            throw insufficient();
        }
        s.money = Math.max(0, s.money - cost.money());
        land.wood = Math.max(0, land.wood - cost.wood());
        land.iron = Math.max(0, land.iron - cost.iron());
        land.food = Math.max(0, land.food - cost.food());
    }

    /** Balances are shown floored with a tiny epsilon; affordability uses the same tolerance. */
    private static boolean lacks(double have, long need) {
        return have + EPSILON < need;
    }

    private static ApiException insufficient() {
        return ApiException.conflict("INSUFFICIENT_RESOURCES", "Not enough money or land resources for this action.");
    }

    /** A fresh land: the balance's default stockpiles and buildings for every founded land. */
    private static PlayerState.Land newLand(Balance b, String cityId, Instant now) {
        PlayerState.Land land = new PlayerState.Land();
        land.id = UUID.randomUUID().toString();
        land.cityId = cityId;
        land.createdAt = now;
        Balance.LandDefaults def = b.landDefaults();
        land.wood = def.wood();
        land.iron = def.iron();
        land.food = def.food();
        for (Balance.StarterBuilding sb : def.buildings()) {
            land.buildings.add(new PlayerState.Building(sb.slot(), sb.type(), sb.level()));
        }
        return land;
    }

    private MeResponse toMe(PlayerStateStore.Locked ctx, PlayerState s, Balance b, Instant now) {
        List<MeResponse.LandDto> lands = new ArrayList<>();
        for (PlayerState.Land l : s.lands) {
            Production.Rates r = Production.rates(l, b, world.multipliers().getOrDefault(l.cityId, 1.0));
            lands.add(new MeResponse.LandDto(l.id, l.cityId, floor(l.wood), floor(l.iron), floor(l.food),
                    Production.capacity(l, b), new MeResponse.RatesDto(r.wood(), r.iron(), r.food(), r.money()),
                    l.buildings.stream().map(x -> new MeResponse.BuildingDto(x.slot, x.type, x.level)).toList(),
                    l.soldiers.stream().map(x -> new MeResponse.SoldierDto(x.type, x.tier, x.count)).toList(),
                    List.copyOf(l.invented)));
        }
        List<MeResponse.LeaderDto> leaders = s.leaders.stream().map(l -> new MeResponse.LeaderDto(l.id, l.name, l.nameZh,
                l.rarity, l.level, l.attack, l.speed, l.leadership, l.attackGrowth, l.speedGrowth, l.leadershipGrowth,
                l.kills,Progression.nextKills(l.level,Progression.LEADER_BASE))).toList();
        String available = s.recruitAvailableAt != null && s.recruitAvailableAt.isAfter(now) ? s.recruitAvailableAt.toString() : null;
        List<MeResponse.JobDto> jobs = s.jobs.stream()
                .sorted(Comparator.comparing((PlayerState.Job j) -> j.finishesAt))
                .map(j -> new MeResponse.JobDto(j.id, j.kind, j.landId, j.targetLandId, j.type, j.slot, j.targetLevel,
                        j.tier, j.count, j.wood, j.iron, j.food, j.moneyCost, j.startedAt.toString(),
                        j.finishesAt.toString(), j.status))
                .toList();
        return new MeResponse(new MeResponse.PlayerDto(String.valueOf(ctx.userId()), ctx.username(), ctx.countryId(),
                floor(s.money), s.level, s.kills,Progression.nextKills(s.level,Progression.PLAYER_BASE),b.dailyMoney(s.level)), lands, leaders, available, jobs);
    }

    private static long floor(double v) {
        return (long) Math.floor(v + EPSILON);
    }
}
