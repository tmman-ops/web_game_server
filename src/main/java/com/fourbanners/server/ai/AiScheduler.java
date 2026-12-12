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
    private final com.fourbanners.server.admin.SeasonGate gate;

    public AiScheduler(AiPilotService pilot,com.fourbanners.server.admin.SeasonGate gate) {
        this.pilot = pilot;
        this.gate = gate;
    }

    /** Check every 30 seconds and execute due bot decisions (supports 1,000 bots at 30-minute intervals). */
    @Scheduled(fixedDelay = 30_000, initialDelay = 15_000, scheduler="aiClock")
    public void runDueBots() {
        gate.run(this::run);
    }

    /** Periodically prune completed/dry-run AI decisions older than 3 days to bound database growth. */
    @Scheduled(fixedDelay = 3_600_000, initialDelay = 60_000, scheduler="aiClock")
    public void cleanupOldDecisions() {
        gate.run(this::cleanup);
    }

    private void run() {
        try {
            var result = pilot.runDue(true);
            if (result.due() > 0) {
                log.info("AI scheduler executed {} due decision(s)", result.due());
            }
        } catch (Exception e) {
            log.warn("AI scheduler pass failed: {}", e.getMessage());
        }
    }

    private void cleanup() {
        try {
            int deleted = pilot.cleanupOldDecisions();
            if (deleted > 0) {
                log.info("AI scheduler pruned {} old ai_decision record(s)", deleted);
            }
        } catch (Exception e) {
            log.warn("AI decision cleanup failed: {}", e.getMessage());
        }
    }
}
