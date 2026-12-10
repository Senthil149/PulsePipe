package com.pulsepipe.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.util.List;

/**
 * Typed configuration for every tunable in PulsePipe. Values come from application.yml and
 * can be overridden with environment variables (e.g. PULSEPIPE_WORKER_COUNT).
 */
@ConfigurationProperties(prefix = "pulsepipe")
public record PulsePipeProperties(
        Security security,
        Worker worker,
        Retry retry,
        Circuit circuit,
        Approval approval,
        Ingestion ingestion,
        Simulator simulator,
        RateLimit rateLimit,
        Stream stream) {

    public record Security(
            String jwtSecret,
            @DefaultValue("480") long jwtTtlMinutes,
            @DefaultValue("http://localhost:5173") List<String> corsAllowedOrigins,
            String bootstrapAdminPassword,
            String bootstrapOperatorPassword,
            String bootstrapViewerPassword) {
    }

    public record Worker(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("4") int count,
            @DefaultValue("10") int batchSize,
            @DefaultValue("250") long pollIntervalMs,
            @DefaultValue("30") long leaseSeconds,
            @DefaultValue("1500") long deliveryTimeoutMs,
            @DefaultValue("5000") long leaseRecoveryIntervalMs) {
    }

    public record Retry(
            @DefaultValue("1000") long baseDelayMs,
            @DefaultValue("60000") long maxDelayMs,
            @DefaultValue("2.0") double multiplier,
            @DefaultValue("true") boolean jitter,
            @DefaultValue("2") int unknownMaxRetries) {
    }

    public record Circuit(
            @DefaultValue("5") int failureThreshold,
            @DefaultValue("20") int slidingWindowSize,
            @DefaultValue("15") int minimumCalls,
            @DefaultValue("50") int failureRateThresholdPercent,
            @DefaultValue("20") long openDurationSeconds,
            @DefaultValue("2") int halfOpenMaxCalls,
            @DefaultValue("2") int halfOpenSuccessThreshold,
            @DefaultValue("20") int resumeRatePerSecond) {
        public Circuit {
            if (slidingWindowSize < 1) {
                throw new IllegalArgumentException("slidingWindowSize must be >= 1");
            }
            if (minimumCalls < 1 || minimumCalls > slidingWindowSize) {
                throw new IllegalArgumentException("minimumCalls must be between 1 and slidingWindowSize");
            }
            if (failureRateThresholdPercent < 1 || failureRateThresholdPercent > 100) {
                throw new IllegalArgumentException("failureRateThresholdPercent must be between 1 and 100");
            }
            if (openDurationSeconds < 1) {
                throw new IllegalArgumentException("openDurationSeconds must be >= 1");
            }
            if (halfOpenMaxCalls < 1 || halfOpenSuccessThreshold < 1) {
                throw new IllegalArgumentException("halfOpenMaxCalls and halfOpenSuccessThreshold must be >= 1");
            }
        }
    }

    public record Approval(
            @DefaultValue("60") long ttlMinutes,
            @DefaultValue("true") boolean requireDistinctApprover,
            @DefaultValue("1000") int maxBulkReplaySize) {
    }

    public record Ingestion(
            @DefaultValue("500") int maxBatchSize,
            @DefaultValue("65536") int maxPayloadBytes,
            @DefaultValue("4194304") long maxRequestBytes) {
    }

    public record Simulator(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("10") long baseLatencyMs,
            @DefaultValue("30") long latencyJitterMs,
            @DefaultValue("5") int trafficEventsPerSecond) {
    }

    public record RateLimit(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("500") int ingestBurst,
            @DefaultValue("250") int ingestPerSecond,
            @DefaultValue("10") int loginPerMinute) {
    }

    public record Stream(
            @DefaultValue("2000") long metricsIntervalMs,
            @DefaultValue("5000") int queueCapacity) {
    }
}
