package com.fourbanners.server.battle;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** One writer per viewer, with at most one pending snapshot. Socket writes never run on the battle clock. */
final class BattleDelivery {
    private final SseEmitter emitter;
    private BattleService.Snapshot pending;
    private boolean sending, closed;

    BattleDelivery(SseEmitter emitter) { this.emitter=emitter; }

    synchronized void offer(BattleService.Snapshot snapshot) {
        if (closed) return;
        pending=snapshot;
        if (!sending) {
            sending=true;
            Thread.startVirtualThread(this::drain);
        }
    }

    synchronized void close() { closed=true; pending=null; }

    private void drain() {
        while (true) {
            BattleService.Snapshot snapshot;
            synchronized (this) {
                if (closed || pending==null) { sending=false; return; }
                snapshot=pending; pending=null;
            }
            try { emitter.send(snapshot); }
            catch (Exception ex) {
                close();
                emitter.completeWithError(ex);
                return;
            }
        }
    }
}
