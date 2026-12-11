package com.pulsepipe.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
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
        Stream stream,
        Webhook webhook) {

    @ConstructorBinding
    public PulsePipeProperties {
    }

    public PulsePipeProperties(
            Security security,
            Worker worker,
            Retry retry,
            Circuit circuit,
            Approval approval,
            Ingestion ingestion,
            Simulator simulator,
            RateLimit rateLimit,
            Stream stream) {
        this(security, worker, retry, circuit, approval, ingestion, simulator, rateLimit, stream,
                new Webhook(null, 5000, 4096, 24, false));
    }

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

    public record Webhook(
            String masterKey,
            @DefaultValue("5000") int defaultTimeoutMs,
            @DefaultValue("4096") int maxResponseBytes,
            @DefaultValue("24") long secretGraceHours,
            @DefaultValue("false") boolean allowLocalTargets) {
        public Webhook {
            if (defaultTimeoutMs < 500 || defaultTimeoutMs > 15_000) {
                throw new IllegalArgumentException("defaultTimeoutMs must be between 500 and 15000");
            }
            if (maxResponseBytes < 256 || maxResponseBytes > 1_048_576) {
                throw new IllegalArgumentException("maxResponseBytes must be between 256 and 1048576");
            }
            if (secretGraceHours < 0 || secretGraceHours > 720) {
                throw new IllegalArgumentException("secretGraceHours must be between 0 and 720");
            }
        }
    }
}
