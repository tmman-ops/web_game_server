package com.fourbanners.server.battle;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;

@Component
public class BattleScheduler {
    private final BattleService battles;
    private final JdbcTemplate jdbc;
    public BattleScheduler(BattleService battles, JdbcTemplate jdbc) { this.battles = battles; this.jdbc = jdbc; }

    @Scheduled(fixedDelay = 10000)
    public void scan() {
        var cities = jdbc.queryForList("SELECT DISTINCT city_id FROM army WHERE state->>'destinationCityId' IS NULL", String.class);
        for (String city : cities) battles.checkAndStart(city);
    }
}
