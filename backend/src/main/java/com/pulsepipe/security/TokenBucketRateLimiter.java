package com.pulsepipe.security;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Small in-memory token bucket keyed by caller. Per-instance only: with several replicas the
 * effective limit is multiplied by the replica count (documented limitation).
 */
public class TokenBucketRateLimiter {
    private final double capacity;
    private final double refillPerNano;
    private final ConcurrentHashMap<String, Bucket> buckets = new ConcurrentHashMap<>();

    public TokenBucketRateLimiter(double capacity, double refillPerSecond) {
        this.capacity = capacity;
        this.refillPerNano = refillPerSecond / 1_000_000_000d;
    }

    public boolean tryAcquire(String key, int permits) {
        if (buckets.size() > 50_000) {
            buckets.clear();
        }
        Bucket bucket = buckets.computeIfAbsent(key, k -> new Bucket(capacity, System.nanoTime()));
        synchronized (bucket) {
            long now = System.nanoTime();
            bucket.tokens = Math.min(capacity, bucket.tokens + (now - bucket.lastRefill) * refillPerNano);
            bucket.lastRefill = now;
            if (bucket.tokens >= permits) {
                bucket.tokens -= permits;
                return true;
            }
            return false;
        }
    }

    private static final class Bucket {
        double tokens;
        long lastRefill;

        Bucket(double tokens, long lastRefill) {
            this.tokens = tokens;
            this.lastRefill = lastRefill;
        }
    }
}
