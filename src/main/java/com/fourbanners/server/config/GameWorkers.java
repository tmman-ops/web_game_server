package com.fourbanners.server.config;

import java.util.concurrent.*;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/** Separate clocks and bounded workers: battle execution cannot occupy the AI scheduler. */
@Configuration
public class GameWorkers {
    private ThreadPoolTaskScheduler scheduler(String prefix) {
        var scheduler=new ThreadPoolTaskScheduler();scheduler.setPoolSize(1);scheduler.setThreadNamePrefix(prefix);return scheduler;
    }
    @Bean public ThreadPoolTaskScheduler battleClock(){return scheduler("battle-clock-");}
    @Bean public ThreadPoolTaskScheduler aiClock(){return scheduler("ai-clock-");}
    @Bean public ThreadPoolTaskScheduler allianceClock(){return scheduler("alliance-clock-");}
    @Bean(destroyMethod="shutdownNow") public ExecutorService aiWorkers(){return Executors.newFixedThreadPool(8,Thread.ofPlatform().name("ai-player-",0).factory());}
}
