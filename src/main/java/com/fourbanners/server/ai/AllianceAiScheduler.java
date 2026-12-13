package com.fourbanners.server.ai;

import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@Component
@ConditionalOnProperty(name="game.ai.scheduler-enabled",havingValue="true",matchIfMissing=true)
public class AllianceAiScheduler {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AllianceAiScheduler.class);
    private final AllianceAiService ai;
    private final com.fourbanners.server.admin.SeasonGate gate;
    public AllianceAiScheduler(AllianceAiService ai,com.fourbanners.server.admin.SeasonGate gate){this.ai=ai;this.gate=gate;}
    @Scheduled(fixedDelay=2000,initialDelay=5000,scheduler="allianceClock")
    public void tick(){
        gate.run(() -> {
            try {
                ai.tick();
            } catch (Exception e) {
                log.warn("Alliance AI scheduler pass failed: {}", e.getMessage());
            }
        });
    }
}
