package com.fourbanners.server.economy;

import java.util.List;

/** Private state for the authenticated player only. Balances are floored to whole units. */
public record MeResponse(PlayerDto player, List<LandDto> lands, List<LeaderDto> leaders, String recruitAvailableAt) {

    public record PlayerDto(String id, String username, String countryId, long money, int level, long kills) {
    }

    public record RatesDto(double wood, double iron, double food, double money) {
    }

    public record BuildingDto(int slot, String type, int level) {
    }

    public record SoldierDto(String type, int tier, long count) {
    }

    public record LandDto(String id, String cityId, long wood, long iron, long food, long capacity, RatesDto production,
                          List<BuildingDto> buildings, List<SoldierDto> soldiers) {
    }

    public record LeaderDto(String id, String name, String nameZh, String rarity, int level, int attack, int speed,
                            int leadership, double attackGrowth, double speedGrowth, double leadershipGrowth) {
    }
}
