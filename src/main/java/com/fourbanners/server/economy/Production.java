package com.fourbanners.server.economy;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import com.fourbanners.server.balance.Balance;

/** Pure production and settlement rules. */
public final class Production {

    private Production() {
    }

    public record Rates(double wood, double iron, double food, double money) {
    }

    /** Per-hour rates: base rate x building level x city multiplier, summed per resource. */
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
            double r = balance.building(type).baseProductionPerHour() * b.level * multiplier;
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
     * Credits production accrued since {@code settledAt} using {@code balance} (the balance in
     * effect for that interval) and grants each not-yet-granted UTC day's money exactly once.
     */
    public static void settle(PlayerState s, Balance balance, Map<String, Double> cityMultipliers, Instant now) {
        if (s.settledAt == null) {
            s.settledAt = now;
        }
        if (now.isAfter(s.settledAt)) {
            double hours = Duration.between(s.settledAt, now).toNanos() / 3.6e12;
            for (PlayerState.Land land : s.lands) {
                Rates r = rates(land, balance, cityMultipliers.getOrDefault(land.cityId, 1.0));
                long cap = capacity(land, balance);
                land.wood = accrue(land.wood, r.wood() * hours, cap);
                land.iron = accrue(land.iron, r.iron() * hours, cap);
                land.food = accrue(land.food, r.food() * hours, cap);
                s.money += r.money() * hours;
            }
            s.settledAt = now;
        }
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        if (s.lastDailyDate == null) {
            s.lastDailyDate = today.minusDays(1);
        }
        if (today.isAfter(s.lastDailyDate)) {
            long days = ChronoUnit.DAYS.between(s.lastDailyDate, today);
            s.money += days * (double) balance.dailyMoney(s.level);
            s.lastDailyDate = today;
        }
    }

    /** Production never pushes a stock above the cap, but never removes stock already above it. */
    static double accrue(double current, double produced, long cap) {
        if (current >= cap) {
            return current;
        }
        return Math.min(cap, current + produced);
    }
}
