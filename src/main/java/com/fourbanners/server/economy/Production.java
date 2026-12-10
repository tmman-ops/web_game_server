package com.fourbanners.server.economy;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Map;

import com.fourbanners.server.balance.Balance;

/** Pure production, settlement and timed-job completion rules. */
public final class Production {

    private static final double EPSILON = 1e-6;

    private Production() {
    }

    public record Rates(double wood, double iron, double food, double money) {
    }

    /**
     * Per-hour rates: base rate x production multiplier x building level x city multiplier,
     * summed per resource.
     */
    public static Rates rates(PlayerState.Land land, Balance balance, double multiplier) {
        double wood = 0;
        double iron = 0;
        double food = 0;
        double money = 0;
        for (PlayerState.Building b : land.buildings) {
            BuildingType type = BuildingType.parse(b.type);
            if (type == null || type.resource() == null) {
                continue;
            }
            double r = balance.effectiveProductionPerHour(type) * b.level * multiplier;
            switch (type.resource()) {
                case "wood" -> wood += r;
                case "iron" -> iron += r;
                case "food" -> food += r;
                case "money" -> money += r;
                default -> {
                }
            }
        }
        return new Rates(wood, iron, food, money);
    }

    /** Per-resource storage cap for wood, iron and food (money is uncapped). */
    public static long capacity(PlayerState.Land land, Balance balance) {
        long levels = 0;
        for (PlayerState.Building b : land.buildings) {
            if (BuildingType.WAREHOUSE.name().equals(b.type)) {
                levels += b.level;
            }
        }
        return balance.baseCapacity() + balance.warehouseCapacityPerLevel() * levels;
    }

    /**
     * Advances the player to {@code now} using {@code balance} (the balance in effect for the whole
     * interval since {@code settledAt}).
     *
     * <p>Production is settled in segments: due jobs complete in {@code finishesAt} order, and
     * production is credited up to each completion instant before the job's effect (new building
     * level, soldiers, delivery) is applied. A transfer whose delivery does not fully fit the
     * destination's storage becomes {@code WAITING_STORAGE} and is retried at every later event
     * boundary (start, each completion, end) until it fits in full; resources are never discarded.
     * Each UTC day's money is granted exactly once. Idempotent for a repeated {@code now}.
     */
    public static void settle(PlayerState s, Balance balance, Map<String, Double> cityMultipliers, Instant now) {
        if (s.settledAt == null) {
            s.settledAt = now;
        }
        if (s.jobs == null) {
            s.jobs = new ArrayList<>();
        }
        deliverWaiting(s, balance);
        while (true) {
            PlayerState.Job next = nextDue(s, now);
            if (next == null) {
                break;
            }
            accrue(s, balance, cityMultipliers, next.finishesAt);
            complete(s, next, balance);
            deliverWaiting(s, balance);
        }
        accrue(s, balance, cityMultipliers, now);
        deliverWaiting(s, balance);

        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        if (s.lastDailyDate == null) {
            s.lastDailyDate = today.minusDays(1);
        }
        if (today.isAfter(s.lastDailyDate)) {
            long days = ChronoUnit.DAYS.between(s.lastDailyDate, today);
            s.money += days * (double) balance.dailyMoney(s.level);
            s.lastDailyDate = today;
        }
        // Existing players keep their historical kill credit; past days use the old level.
        s.level=Math.max(s.level,Progression.level(s.kills,Progression.PLAYER_BASE));
    }

    /** Earliest PENDING job due by {@code now}; ties keep creation order. */
    private static PlayerState.Job nextDue(PlayerState s, Instant now) {
        PlayerState.Job best = null;
        for (PlayerState.Job j : s.jobs) {
            if (PlayerState.Job.PENDING.equals(j.status) && !j.finishesAt.isAfter(now)
                    && (best == null || j.finishesAt.isBefore(best.finishesAt))) {
                best = j;
            }
        }
        return best;
    }

    private static void accrue(PlayerState s, Balance balance, Map<String, Double> cityMultipliers, Instant until) {
        if (!until.isAfter(s.settledAt)) {
            return;
        }
        double hours = Duration.between(s.settledAt, until).toNanos() / 3.6e12;
        for (PlayerState.Land land : s.lands) {
            Rates r = rates(land, balance, cityMultipliers.getOrDefault(land.cityId, 1.0));
            long cap = capacity(land, balance);
            land.wood = accrue(land.wood, r.wood() * hours, cap);
            land.iron = accrue(land.iron, r.iron() * hours, cap);
            land.food = accrue(land.food, r.food() * hours, cap);
            s.money += r.money() * hours;
        }
        s.settledAt = until;
    }

    private static void complete(PlayerState s, PlayerState.Job job, Balance balance) {
        switch (job.kind) {
            case PlayerState.Job.BUILD -> {
                PlayerState.Land land = land(s, job.landId);
                if (land != null) {
                    PlayerState.Building existing = land.buildingAt(job.slot);
                    if (existing == null) {
                        land.buildings.add(new PlayerState.Building(job.slot, job.type, job.targetLevel));
                        land.buildings.sort(Comparator.comparingInt(x -> x.slot));
                    } else if (existing.type.equals(job.type)) {
                        existing.level = Math.max(existing.level, job.targetLevel);
                    }
                }
                s.jobs.remove(job);
            }
            case PlayerState.Job.TRAIN -> {
                PlayerState.Land land = land(s, job.landId);
                if (land != null) {
                    addSoldiers(land, job.type, job.tier, job.count);
                }
                s.jobs.remove(job);
            }
            case PlayerState.Job.INVENT -> {
                PlayerState.Land land = land(s, job.landId);
                if (land != null && job.type != null && job.tier != null) {
                    land.invent(job.type, job.tier);
                }
                s.jobs.remove(job);
            }
            case PlayerState.Job.TRANSFER -> {
                if (!tryDeliver(s, job, balance)) {
                    job.status = PlayerState.Job.WAITING_STORAGE;
                }
            }
            default -> s.jobs.remove(job);
        }
    }

    private static void deliverWaiting(PlayerState s, Balance balance) {
        for (PlayerState.Job j : new ArrayList<>(s.jobs)) {
            if (PlayerState.Job.WAITING_STORAGE.equals(j.status)) {
                tryDeliver(s, j, balance);
            }
        }
    }

    /** Delivers the whole shipment if it fits under the destination cap; removes the job on success. */
    private static boolean tryDeliver(PlayerState s, PlayerState.Job job, Balance balance) {
        PlayerState.Land target = land(s, job.targetLandId);
        if (target == null) {
            // Destination no longer exists: return the shipment to its source rather than lose it.
            target = land(s, job.landId);
            if (target == null) {
                s.jobs.remove(job);
                return true;
            }
        } else {
            long cap = capacity(target, balance);
            if (!fits(target.wood, job.wood, cap) || !fits(target.iron, job.iron, cap) || !fits(target.food, job.food, cap)) {
                return false;
            }
        }
        target.wood += job.wood;
        target.iron += job.iron;
        target.food += job.food;
        s.jobs.remove(job);
        return true;
    }

    private static boolean fits(double stock, long amount, long cap) {
        return amount == 0 || stock + amount <= cap + EPSILON;
    }

    static void addSoldiers(PlayerState.Land land, String type, int tier, long count) {
        for (PlayerState.SoldierStack st : land.soldiers) {
            if (st.type.equals(type) && st.tier == tier) {
                st.count += count;
                return;
            }
        }
        land.soldiers.add(new PlayerState.SoldierStack(type, tier, count));
        land.soldiers.sort(Comparator.<PlayerState.SoldierStack, String>comparing(x -> x.type).thenComparingInt(x -> x.tier));
    }

    private static PlayerState.Land land(PlayerState s, String id) {
        if (id == null) {
            return null;
        }
        for (PlayerState.Land l : s.lands) {
            if (id.equals(l.id)) {
                return l;
            }
        }
        return null;
    }

    /** Production never pushes a stock above the cap, but never removes stock already above it. */
    static double accrue(double current, double produced, long cap) {
        if (current >= cap) {
            return current;
        }
        return Math.min(cap, current + produced);
    }
}
