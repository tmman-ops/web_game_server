package com.fourbanners.server.admin;

import java.util.concurrent.locks.ReentrantReadWriteLock;
import org.springframework.stereotype.Component;

/** Single-server maintenance barrier. Normal AI, battle and HTTP work remains concurrent. */
@Component
public class SeasonGate {
    final ReentrantReadWriteLock lock = new ReentrantReadWriteLock(true);
    public void run(Runnable work) {
        lock.readLock().lock();
        try { work.run(); } finally { lock.readLock().unlock(); }
    }
}
