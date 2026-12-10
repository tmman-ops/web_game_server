package com.fourbanners.server.ai;

import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Component
@ConditionalOnProperty(name="game.ai.scheduler-enabled",havingValue="true",matchIfMissing=true)
public class AllianceAiScheduler {
    private final AllianceAiService ai;
    public AllianceAiScheduler(AllianceAiService ai){this.ai=ai;}
    @Scheduled(fixedDelay=2000,initialDelay=5000,scheduler="allianceClock")
    public void tick(){ai.tick();}
}
