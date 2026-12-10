package com.fourbanners.server.battle;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Component
@ConditionalOnProperty(name="game.battle.scheduler-enabled", havingValue="true", matchIfMissing=true)
public class BattleScheduler {
    private final BattleService battles;
    public BattleScheduler(BattleService battles) { this.battles=battles; }
    @Scheduled(fixedDelay=250,scheduler="battleClock")
    public void scan() { battles.tick(); }
}
