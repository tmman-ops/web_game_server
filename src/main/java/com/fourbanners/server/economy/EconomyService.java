package com.fourbanners.server.economy;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.fourbanners.server.api.ApiException;
import com.fourbanners.server.balance.Balance;
import com.fourbanners.server.balance.BalanceService;
import com.fourbanners.server.world.WorldService;

/**
 * Private economy commands. Each public method is one transaction: lock the player's row,
 * settle elapsed production at the current (pre-change) rates, validate, mutate, save.
 * Validation failures throw before saving, so a rejected command spends nothing.
 */
@Service
public class EconomyService {

    private static final double EPSILON = 1e-6;

    private final PlayerStateStore store;
    private final BalanceService balances;
    private final WorldService world;
    private final Clock clock;

    public EconomyService(PlayerStateStore store, BalanceService balances, WorldService world, Clock clock) {
        this.store = store;
        this.balances = balances;
        this.world = world;
        this.clock = clock;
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
        PlayerState.Land land = newLand(homeCityId, now);
        land.wood = st.wood();
        land.iron = st.iron();
        land.food = st.food();
        for (Balance.StarterBuilding sb : st.buildings()) {
            land.buildings.add(new PlayerState.Building(sb.slot(), sb.type(), sb.level()));
        }
        s.lands.add(land);
        return s;
    }

    @Transactional
    public MeResponse me(long userId) {
        return mutate(userId, s -> {
        });
    }

    @Transactional
    public MeResponse establishLand(long userId, String cityId) {
        return mutateWithContext(userId, (ctx, s) -> {
            Balance b = balances.current();
            WorldService.CityDto city = friendlyCity(ctx.countryId(), cityId);
            if (s.lands.size() >= b.maxLands()) {
                throw ApiException.conflict("LAND_LIMIT_REACHED", "You already own the maximum of " + b.maxLands() + " lands.");
            }
            for (PlayerState.Land l : s.lands) {
                if (l.cityId.equals(city.id())) {
                    throw ApiException.conflict("LAND_ALREADY_IN_CITY", "You already own a land in this city.");
                }
            }
            spend(s, null, new Balance.Cost(b.landCost(), 0, 0, 0));
            s.lands.add(newLand(city.id(), clock.instant()));
        });
    }

    @Transactional
    public MeResponse build(long userId, String landId, Integer slot, String typeName) {
        return mutate(userId, (s) -> {
            Balance b = balances.current();
            PlayerState.Land land = ownLand(s, landId);
            if (slot == null || slot < 0 || slot >= Balance.SLOTS) {
                throw ApiException.badRequest("INVALID_SLOT", "Slot must be an integer from 0 to 15.");
            }
            BuildingType type = BuildingType.parse(typeName);
            if (type == null) {
                throw ApiException.badRequest("INVALID_BUILDING_TYPE", "Unknown building type.");
            }
            PlayerState.Building existing = land.buildingAt(slot);
            int targetLevel;
            if (existing == null) {
                targetLevel = 1;
            } else if (!existing.type.equals(type.name())) {
                throw ApiException.conflict("SLOT_OCCUPIED", "This slot already holds a different building.");
            } else if (existing.level >= Balance.MAX_BUILDING_LEVEL) {
                throw ApiException.conflict("MAX_LEVEL_REACHED", "This building is already at the maximum level.");
            } else {
                targetLevel = existing.level + 1;
            }
            spend(s, land, b.building(type).cost().times(targetLevel));
            if (existing == null) {
                land.buildings.add(new PlayerState.Building(slot, type.name(), 1));
                land.buildings.sort(Comparator.comparingInt(x -> x.slot));
            } else {
                existing.level = targetLevel;
            }
        });
    }

    @Transactional
    public MeResponse recruit(long userId, String cityId) {
        return mutateWithContext(userId, (ctx, s) -> {
            Balance b = balances.current();
            WorldService.CityDto city = friendlyCity(ctx.countryId(), cityId);
            boolean hasLand = s.lands.stream().anyMatch(l -> l.cityId.equals(city.id()));
            if (!hasLand) {
                throw ApiException.conflict("NO_LAND_IN_CITY", "You need a land in this city to recruit here.");
            }
            if (s.leaders.size() >= b.maxLeaders()) {
                throw ApiException.conflict("LEADER_LIMIT_REACHED", "You already have the maximum of " + b.maxLeaders() + " leaders.");
            }
            Instant now = clock.instant();
            if (s.recruitAvailableAt != null && now.isBefore(s.recruitAvailableAt)) {
                throw ApiException.conflict("RECRUIT_COOLDOWN", "Recruitment is on cooldown until " + s.recruitAvailableAt + ".");
            }
            spend(s, null, new Balance.Cost(b.recruitCost(), 0, 0, 0));
            s.leaders.add(LeaderGenerator.roll(b, ThreadLocalRandom.current(), now, city.id()));
            s.recruitAvailableAt = now.plusSeconds(b.recruitCooldownSeconds());
        });
    }

    @Transactional
    public MeResponse train(long userId, String landId, String typeName, Integer tier, Integer count) {
        return mutate(userId, s -> {
            Balance b = balances.current();
            PlayerState.Land land = ownLand(s, landId);
            UnitType type = UnitType.parse(typeName);
            if (type == null) {
                throw ApiException.badRequest("INVALID_UNIT_TYPE", "Unknown unit type.");
            }
            if (tier == null || tier < 1 || tier > Balance.TIERS) {
                throw ApiException.badRequest("INVALID_TIER", "Tier must be an integer from 1 to 4.");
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
            if (barracks < tier) {
                throw ApiException.conflict("TIER_LOCKED", "Tier " + tier + " requires a " + type.building() + " of level " + tier + ".");
            }
            spend(s, land, b.unitCost(type, tier).times(count));
            for (PlayerState.SoldierStack st : land.soldiers) {
                if (st.type.equals(type.name()) && st.tier == tier) {
                    st.count += count;
                    return;
                }
            }
            land.soldiers.add(new PlayerState.SoldierStack(type.name(), tier, count));
            land.soldiers.sort(Comparator.<PlayerState.SoldierStack, String>comparing(x -> x.type).thenComparingInt(x -> x.tier));
        });
    }

    /** Instant prototype logistics; both sides are locked in the same player's transaction. */
    @Transactional
    public MeResponse transfer(long userId, String sourceId, String targetId, Integer wood, Integer iron, Integer food) {
        return mutateWithContext(userId, (ctx, s) -> {
            PlayerState.Land source = ownLand(s, sourceId);
            PlayerState.Land target = ownLand(s, targetId);
            friendlyCity(ctx.countryId(), source.cityId);
            friendlyCity(ctx.countryId(), target.cityId);
            if (source == target || wood == null || iron == null || food == null
                    || wood < 0 || iron < 0 || food < 0 || wood > 1_000_000 || iron > 1_000_000 || food > 1_000_000
                    || (long) wood + iron + food == 0) {
                throw ApiException.badRequest("INVALID_TRANSFER", "Choose another owned land and positive whole-number supplies.");
            }
            long cap = Production.capacity(target, balances.current());
            if (target.wood + wood > cap || target.iron + iron > cap || target.food + food > cap) {
                throw ApiException.conflict("STORAGE_FULL", "The destination has insufficient warehouse capacity.");
            }
            spend(s, source, new Balance.Cost(0, wood, iron, food));
            target.wood += wood;
            target.iron += iron;
            target.food += food;
        });
    }

    // --- helpers -------------------------------------------------------------------------

    private interface Mutation {
        void apply(PlayerStateStore.Locked ctx, PlayerState s);
    }

    private MeResponse mutate(long userId, Consumer<PlayerState> m) {
        return mutateWithContext(userId, (ctx, s) -> m.accept(s));
    }

    private MeResponse mutateWithContext(long userId, Mutation m) {
        PlayerStateStore.Locked ctx = store.lockAndLoad(userId);
        if (ctx == null) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PLAYER_NOT_FOUND", "No player state exists for this account.");
        }
        PlayerState s = ctx.state();
        Production.settle(s, balances.current(), world.multipliers(), clock.instant());
        m.apply(ctx, s);
        store.save(userId, s);
        return toMe(ctx, s);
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

    private static PlayerState.Land newLand(String cityId, Instant now) {
        PlayerState.Land land = new PlayerState.Land();
        land.id = UUID.randomUUID().toString();
        land.cityId = cityId;
        land.createdAt = now;
        return land;
    }

    private MeResponse toMe(PlayerStateStore.Locked ctx, PlayerState s) {
        Balance b = balances.current();
        List<MeResponse.LandDto> lands = new ArrayList<>();
        for (PlayerState.Land l : s.lands) {
            Production.Rates r = Production.rates(l, b, world.multipliers().getOrDefault(l.cityId, 1.0));
            lands.add(new MeResponse.LandDto(l.id, l.cityId, floor(l.wood), floor(l.iron), floor(l.food),
                    Production.capacity(l, b), new MeResponse.RatesDto(r.wood(), r.iron(), r.food(), r.money()),
                    l.buildings.stream().map(x -> new MeResponse.BuildingDto(x.slot, x.type, x.level)).toList(),
                    l.soldiers.stream().map(x -> new MeResponse.SoldierDto(x.type, x.tier, x.count)).toList()));
        }
        List<MeResponse.LeaderDto> leaders = s.leaders.stream().map(l -> new MeResponse.LeaderDto(l.id, l.name, l.nameZh,
                l.rarity, l.level, l.attack, l.speed, l.leadership, l.attackGrowth, l.speedGrowth, l.leadershipGrowth)).toList();
        Instant now = clock.instant();
        String available = s.recruitAvailableAt != null && s.recruitAvailableAt.isAfter(now) ? s.recruitAvailableAt.toString() : null;
        return new MeResponse(new MeResponse.PlayerDto(String.valueOf(ctx.userId()), ctx.username(), ctx.countryId(),
                floor(s.money), s.level, s.kills), lands, leaders, available);
    }

    private static long floor(double v) {
        return (long) Math.floor(v + EPSILON);
    }
}
