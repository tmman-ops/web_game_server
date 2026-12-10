package com.fourbanners.server.economy;

import java.util.List;

/** Private state for the authenticated player only. Balances are floored to whole units. */
public record MeResponse(PlayerDto player, List<LandDto> lands, List<LeaderDto> leaders, String recruitAvailableAt,
                         List<JobDto> jobs) {

    public record PlayerDto(String id, String username, String countryId, long money, int level, long kills,
                            long nextLevelKills,long dailyMoney) {
    }

    public record RatesDto(double wood, double iron, double food, double money) {
    }

    public record BuildingDto(int slot, String type, int level) {
    }

    public record SoldierDto(String type, int tier, long count) {
    }

    public record LandDto(String id, String cityId, long wood, long iron, long food, long capacity, RatesDto production,
                          List<BuildingDto> buildings, List<SoldierDto> soldiers, List<String> invented) {
    }

    public record LeaderDto(String id, String name, String nameZh, String rarity, int level, int attack, int speed,
                            int leadership, double attackGrowth, double speedGrowth, double leadershipGrowth,
                            long kills,long nextLevelKills) {
    }

    /**
     * A pending timed job ({@code kind} BUILD|TRAIN|TRANSFER, {@code status} PENDING|WAITING_STORAGE).
     * Costs were charged when queued: {@code wood/iron/food} are the resources paid (BUILD/TRAIN)
     * or carried (TRANSFER); {@code moneyCost} is the money paid or the transfer fee.
     */
    public record JobDto(String id, String kind, String landId, String targetLandId, String type, Integer slot,
                         Integer targetLevel, Integer tier, Integer count, long wood, long iron, long food, long moneyCost,
                         String startedAt, String finishesAt, String status) {
    }
}
