package com.fourbanners.server.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name="game.ai.scheduler-enabled", havingValue="true", matchIfMissing=true)
public class AiScheduler {
    private static final Logger log = LoggerFactory.getLogger(AiScheduler.class);
    private final AiPilotService pilot;

    public AiScheduler(AiPilotService pilot) {
        this.pilot = pilot;
    }

    /** Check every 60 seconds and execute any due bot decisions. */
    @Scheduled(fixedDelay = 60_000, initialDelay = 30_000, scheduler="aiClock")
    public void runDueBots() {
        try {
            var result = pilot.runDue(true);
            if (result.due() > 0) {
                log.info("AI scheduler executed {} due decision(s)", result.due());
            }
        } catch (Exception e) {
            log.warn("AI scheduler pass failed: {}", e.getMessage());
        }
    }
}
