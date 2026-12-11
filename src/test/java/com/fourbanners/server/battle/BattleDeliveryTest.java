package com.fourbanners.server.battle;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class BattleDeliveryTest {
    @Test void blockedViewerDoesNotBlockPublisherOrOtherViewersAndCatchesUpToLatest() throws Exception {
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        var received=new LinkedBlockingQueue<Object>();
        var healthyReceived=new LinkedBlockingQueue<Object>();
        var slow=new BattleDelivery(new SseEmitter() {
            @Override public void send(Object value) throws IOException {
                entered.countDown();
                try { if(!release.await(5,TimeUnit.SECONDS)) throw new IOException("Test timed out"); }
                catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
                received.add(value);
            }
        });
        var healthy=new BattleDelivery(new SseEmitter() {
            @Override public void send(Object value) { healthyReceived.add(value); }
        });
        var first=snapshot(1); var last=snapshot(100);
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(1),()->slow.offer(first));
            assertThat(entered.await(1,TimeUnit.SECONDS)).isTrue();
            assertTimeoutPreemptively(Duration.ofSeconds(1),()-> {
                for(int i=2;i<100;i++) slow.offer(snapshot(i));
                slow.offer(last); healthy.offer(last);
            });
            assertThat(healthyReceived.poll(1,TimeUnit.SECONDS)).isEqualTo(last);
            release.countDown();
            assertThat(received.poll(1,TimeUnit.SECONDS)).isEqualTo(first);
            assertThat(received.poll(1,TimeUnit.SECONDS)).isEqualTo(last);
            assertThat(received).isEmpty();
        } finally { release.countDown(); slow.close(); healthy.close(); }
    }

    private BattleService.Snapshot snapshot(long seq) {
        return new BattleService.Snapshot(1,"city", "RUNNING",null,List.of(),java.util.Map.of("seq",seq),2000);
    }
}
