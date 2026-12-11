package com.fourbanners.server.battle;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Component
@ConditionalOnProperty(name="game.battle.scheduler-enabled", havingValue="true", matchIfMissing=true)
public class BattleScheduler {
    private final BattleService battles;
    private final com.fourbanners.server.admin.SeasonGate gate;
    public BattleScheduler(BattleService battles,com.fourbanners.server.admin.SeasonGate gate) { this.battles=battles;this.gate=gate; }
    @Scheduled(fixedDelay=250,scheduler="battleClock")
    public void scan() { gate.run(battles::tick); }
}
