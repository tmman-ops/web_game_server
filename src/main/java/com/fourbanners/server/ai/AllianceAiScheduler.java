package com.fourbanners.server.ai;

import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Component
@ConditionalOnProperty(name="game.ai.scheduler-enabled",havingValue="true",matchIfMissing=true)
public class AllianceAiScheduler {
    private final AllianceAiService ai;
    private final com.fourbanners.server.admin.SeasonGate gate;
    public AllianceAiScheduler(AllianceAiService ai,com.fourbanners.server.admin.SeasonGate gate){this.ai=ai;this.gate=gate;}
    @Scheduled(fixedDelay=2000,initialDelay=5000,scheduler="allianceClock")
    public void tick(){gate.run(ai::tick);}
}
