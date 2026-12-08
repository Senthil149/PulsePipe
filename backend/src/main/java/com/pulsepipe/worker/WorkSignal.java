package com.pulsepipe.worker;

import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Lets ingestion wake idle workers immediately instead of waiting for the next poll.
 * Polling still happens, so a missed signal only costs one poll interval.
 */
@Component
public class WorkSignal {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition available = lock.newCondition();

    public void notifyWork() {
        lock.lock();
        try {
            available.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public void awaitWork(long timeoutMs) throws InterruptedException {
        lock.lock();
        try {
            available.await(timeoutMs, TimeUnit.MILLISECONDS);
        } finally {
            lock.unlock();
        }
    }
}
