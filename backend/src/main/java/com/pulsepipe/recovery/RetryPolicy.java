package com.pulsepipe.recovery;

import com.pulsepipe.config.PulsePipeProperties;
import org.springframework.stereotype.Component;

import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;

/**
 * Exponential backoff: {@code delay(n) = min(maxDelay, baseDelay * multiplier^(n-1))} for retry n (1-based).
 * With jitter enabled we use "equal jitter": half the delay is fixed and half is random, which spreads
 * retries from a burst of failures while keeping a guaranteed minimum wait.
 */
@Component
public class RetryPolicy {
    private final long baseDelayMs;
    private final long maxDelayMs;
    private final double multiplier;
    private final boolean jitter;
    private final DoubleSupplier random;

    @org.springframework.beans.factory.annotation.Autowired
    public RetryPolicy(PulsePipeProperties props) {
        this(props.retry().baseDelayMs(), props.retry().maxDelayMs(), props.retry().multiplier(), props.retry().jitter(),
                () -> ThreadLocalRandom.current().nextDouble());
    }

    public RetryPolicy(long baseDelayMs, long maxDelayMs, double multiplier, boolean jitter, DoubleSupplier random) {
        if (baseDelayMs <= 0 || maxDelayMs < baseDelayMs || multiplier < 1.0) {
            throw new IllegalArgumentException("Invalid retry configuration");
        }
        this.baseDelayMs = baseDelayMs;
        this.maxDelayMs = maxDelayMs;
        this.multiplier = multiplier;
        this.jitter = jitter;
        this.random = random;
    }

    public long delayForRetry(int retryNumber) {
        int n = Math.max(1, retryNumber);
        double raw = baseDelayMs * Math.pow(multiplier, n - 1);
        long capped = (long) Math.min(maxDelayMs, raw);
        if (!jitter) {
            return capped;
        }
        long half = capped / 2;
        double sample = Math.max(0.0, Math.min(1.0, random.getAsDouble()));
        return Math.min(capped, half + (long) (sample * (capped - half)));
    }
}
