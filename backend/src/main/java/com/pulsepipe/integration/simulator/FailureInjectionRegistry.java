package com.pulsepipe.integration.simulator;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.springframework.stereotype.Component;

/**
 * Per-destination failure injection for demos and tests. In-memory and per-instance by design: it is
 * a test harness, not production state. An injection ends when its duration expires or after
 * {@code maxFailures} injected failures, after which the destination "recovers".
 */
@Component
public class FailureInjectionRegistry {
    private final Map<String, Injection> injections = new ConcurrentHashMap<>();

    public Injection set(String destination, FailureMode mode, int ratePercent, Instant expiresAt, Integer maxFailures) {
        Injection injection = new Injection(destination, mode, ratePercent, expiresAt,
                maxFailures == null ? null : new AtomicInteger(maxFailures));
        if (mode == FailureMode.NONE) {
            injections.remove(destination);
        } else {
            injections.put(destination, injection);
        }
        return injection;
    }

    public void clear(String destination) {
        injections.remove(destination);
    }

    public void clearAll() {
        injections.clear();
    }

    public List<Injection> active() {
        injections.values().removeIf(Injection::isExhausted);
        return List.copyOf(injections.values());
    }

    /** Decides whether this call should fail, consuming one failure from the budget if so. */
    public Optional<FailureMode> nextFailure(String destination) {
        Injection injection = injections.get(destination);
        if (injection == null) {
            return Optional.empty();
        }
        if (injection.isExhausted()) {
            injections.remove(destination, injection);
            return Optional.empty();
        }
        if (ThreadLocalRandom.current().nextInt(100) >= injection.ratePercent) {
            return Optional.empty();
        }
        if (injection.remaining != null && injection.remaining.getAndDecrement() <= 0) {
            return Optional.empty();
        }
        injection.injected.incrementAndGet();
        return Optional.of(injection.mode);
    }

    public static final class Injection {
        public final String destination;
        public final FailureMode mode;
        public final int ratePercent;
        public final Instant expiresAt;
        final AtomicInteger remaining;
        final AtomicLong injected = new AtomicLong();

        Injection(String destination, FailureMode mode, int ratePercent, Instant expiresAt, AtomicInteger remaining) {
            this.destination = destination;
            this.mode = mode;
            this.ratePercent = ratePercent;
            this.expiresAt = expiresAt;
            this.remaining = remaining;
        }

        boolean isExhausted() {
            return (expiresAt != null && Instant.now().isAfter(expiresAt)) || (remaining != null && remaining.get() <= 0);
        }

        public Integer remainingFailures() {
            return remaining == null ? null : Math.max(0, remaining.get());
        }

        public long injectedFailures() {
            return injected.get();
        }
    }
}
