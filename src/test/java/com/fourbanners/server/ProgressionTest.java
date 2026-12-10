package com.fourbanners.server;

import java.time.*;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import com.fourbanners.server.economy.*;
import com.fourbanners.server.balance.*;

class ProgressionTest {
    @Test void doublingGapsAndFractionalGrowthSurviveMultipleCredits() {
        assertThat(Progression.LEADER_BASE).isEqualTo(100);
        assertThat(Progression.level(99,100)).isEqualTo(1);
        assertThat(Progression.level(100,100)).isEqualTo(2);
        assertThat(Progression.level(299,100)).isEqualTo(2);
        assertThat(Progression.level(300,100)).isEqualTo(3);
        assertThat(Progression.nextKills(3,100)).isEqualTo(700);
        assertThat(Progression.PLAYER_BASE).isEqualTo(2500);
        assertThat(Progression.level(2499,Progression.PLAYER_BASE)).isEqualTo(1);
        assertThat(Progression.level(2500,Progression.PLAYER_BASE)).isEqualTo(2);
        assertThat(Progression.level(7499,Progression.PLAYER_BASE)).isEqualTo(2);
        assertThat(Progression.level(7500,Progression.PLAYER_BASE)).isEqualTo(3);
        var leader=new PlayerState.Leader();leader.level=1;leader.attack=40;leader.speed=30;leader.leadership=50;
        leader.attackGrowth=.6;leader.speedGrowth=1.2;leader.leadershipGrowth=2.5;
        Progression.credit(leader,100);Progression.credit(leader,200);
        assertThat(leader.attack).isEqualTo(41);assertThat(leader.speed).isEqualTo(32);assertThat(leader.leadership).isEqualTo(55);
        assertThat(Progression.level(Long.MAX_VALUE,1000)).isGreaterThan(1);
        assertThat(Progression.nextKills(100,1000)).isEqualTo(Long.MAX_VALUE);
    }
    @Test void dailyRewardSettlesOldDaysBeforePromotionAndOnlyOncePerUtcDay() throws Exception {
        Balance balance;
        try(var stream=getClass().getResourceAsStream("/balance-default.json")) {
            balance=BalanceService.STRICT.readValue(stream,Balance.class);
        }
        var s=new PlayerState();s.level=1;s.kills=5000;s.lastDailyDate=LocalDate.of(2026,1,1);
        var now=Instant.parse("2026-01-04T12:00:00Z");s.settledAt=now;
        Production.settle(s,balance,Map.of(),now);
        assertThat(s.money).isEqualTo(1500);assertThat(s.level).isEqualTo(2);
        Production.settle(s,balance,Map.of(),now);assertThat(s.money).isEqualTo(1500);
        Production.settle(s,balance,Map.of(),now.plusSeconds(86400));assertThat(s.money).isEqualTo(2100);
    }
}
