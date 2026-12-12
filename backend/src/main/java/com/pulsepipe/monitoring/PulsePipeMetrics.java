package com.pulsepipe.monitoring;

import com.pulsepipe.entity.CircuitState;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.worker.DeliveryExecutor;
import com.pulsepipe.worker.WorkerRegistry;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bounded-cardinality Micrometer metrics for PulsePipe ingestion, delivery, retries, DLQ,
 * lease recovery, circuit breakers, and worker saturation.
 *
 * <p>PostgreSQL-derived gauges are refreshed on a short background schedule rather than executed
 * synchronously inside every Prometheus scrape. No event IDs, worker UUIDs, URLs, payloads,
 * or secrets are ever attached as metric tags.
 */
@Component
public class PulsePipeMetrics implements MeterBinder {
    private static final Logger log = LoggerFactory.getLogger(PulsePipeMetrics.class);
    static final int MAX_TRACKED_DESTINATIONS = 64;
    private static final List<EventStatus> TRACKED_STATUSES = List.of(
            EventStatus.PENDING, EventStatus.PROCESSING, EventStatus.RETRY_SCHEDULED,
            EventStatus.PROCESSED, EventStatus.FAILED, EventStatus.DEAD_LETTER, EventStatus.QUARANTINED);

    private final JdbcTemplate jdbc;
    private final WorkerRegistry workers;
    private final DeliveryExecutor deliveryExecutor;
    private final int maxTrackedDestinations;
    private final Set<String> trackedDestinations = ConcurrentHashMap.newKeySet();

    private final Object snapshotLock = new Object();
    private volatile DbSnapshot snapshot = DbSnapshot.empty();
    private final AtomicLong lastSnapshotSuccessEpochSeconds = new AtomicLong(0);
    private final AtomicLong consecutiveSnapshotFailures = new AtomicLong(0);
    private final AtomicLong metricRecordErrors = new AtomicLong(0);

    private volatile MeterRegistry registry;

    @Autowired
    public PulsePipeMetrics(@Nullable JdbcTemplate jdbc,
                            @Nullable WorkerRegistry workers,
                            @Nullable DeliveryExecutor deliveryExecutor) {
        this(jdbc, workers, deliveryExecutor, MAX_TRACKED_DESTINATIONS);
    }

    public PulsePipeMetrics(@Nullable JdbcTemplate jdbc,
                            @Nullable WorkerRegistry workers,
                            @Nullable DeliveryExecutor deliveryExecutor,
                            int maxTrackedDestinations) {
        this.jdbc = jdbc;
        this.workers = workers;
        this.deliveryExecutor = deliveryExecutor;
        this.maxTrackedDestinations = Math.max(1, maxTrackedDestinations);
    }

    @Override
    public void bindTo(MeterRegistry meterRegistry) {
        this.registry = meterRegistry;
        for (EventStatus status : TRACKED_STATUSES) {
            Gauge.builder("pulsepipe.events.queue.depth", this, m -> m.snapshot.queueDepth().getOrDefault(status, 0L))
                    .description("Current number of events in PostgreSQL by status")
                    .tag("status", status.name())
                    .register(meterRegistry);
        }
        Gauge.builder("pulsepipe.events.oldest.pending.age.seconds", this, m -> m.snapshot.oldestPendingAgeSeconds())
                .description("Age in seconds of the oldest due PENDING or RETRY_SCHEDULED event")
                .register(meterRegistry);
        Gauge.builder("pulsepipe.leases.overdue", this, m -> m.snapshot.overdueLeases())
                .description("Current number of PROCESSING events whose lease has expired")
                .register(meterRegistry);
        Gauge.builder("pulsepipe.circuits.open", this, m -> m.snapshot.openCircuits())
                .description("Number of destinations whose circuit breaker is OPEN")
                .register(meterRegistry);
        Gauge.builder("pulsepipe.circuits.half.open", this, m -> m.snapshot.halfOpenCircuits())
                .description("Number of destinations whose circuit breaker is HALF_OPEN")
                .register(meterRegistry);
        Gauge.builder("pulsepipe.metrics.snapshot.last.success.seconds", lastSnapshotSuccessEpochSeconds, AtomicLong::get)
                .description("Unix epoch seconds of the last successful database metrics snapshot refresh")
                .register(meterRegistry);
        Counter.builder("pulsepipe.metrics.snapshot.errors")
                .description("Total failures encountered while refreshing database metrics snapshots")
                .register(meterRegistry);
        Gauge.builder("pulsepipe.workers.active", this, PulsePipeMetrics::activeWorkersCount)
                .description("Number of non-stopped workers on this instance")
                .register(meterRegistry);
        Gauge.builder("pulsepipe.workers.healthy", this, PulsePipeMetrics::healthyWorkersCount)
                .description("Number of workers with a recent heartbeat on this instance")
                .register(meterRegistry);
        Gauge.builder("pulsepipe.delivery.executor.active.threads", this,
                        m -> m.deliveryExecutor == null ? 0 : m.deliveryExecutor.getActiveCount())
                .description("Active delivery executor threads")
                .register(meterRegistry);
        Gauge.builder("pulsepipe.delivery.executor.queue.size", this,
                        m -> m.deliveryExecutor == null ? 0 : m.deliveryExecutor.getQueueSize())
                .description("Queued tasks waiting in the delivery executor")
                .register(meterRegistry);
    }

    /**
     * Refreshes cached database gauges periodically so Prometheus scrapes never execute SQL queries.
     * Collects all values into local variables and swaps the volatile snapshot atomically only after
     * all queries succeed, preventing partial or torn gauge observations.
     */
    @Scheduled(fixedDelayString = "${pulsepipe.monitoring.metrics-refresh-ms:5000}", initialDelay = 1000)
    public void refreshSnapshot() {
        if (jdbc == null) {
            return;
        }
        synchronized (snapshotLock) {
            try {
                Map<EventStatus, Long> freshCounts = new EnumMap<>(EventStatus.class);
                for (EventStatus s : TRACKED_STATUSES) {
                    freshCounts.put(s, 0L);
                }
                jdbc.query("SELECT status, count(*) AS n FROM events GROUP BY status", rs -> {
                    try {
                        EventStatus st = EventStatus.valueOf(rs.getString("status"));
                        if (freshCounts.containsKey(st)) {
                            freshCounts.put(st, rs.getLong("n"));
                        }
                    } catch (IllegalArgumentException ignored) {
                        // ignore unknown historical statuses
                    }
                });

                Long oldestAgeRaw = jdbc.queryForObject("""
                        SELECT COALESCE(FLOOR(EXTRACT(EPOCH FROM (now() - MIN(created_at)))), 0)::bigint
                          FROM events
                         WHERE status = 'PENDING' OR (status = 'RETRY_SCHEDULED' AND next_retry_at <= now())""",
                        Long.class);
                long freshOldestAge = oldestAgeRaw == null ? 0L : Math.max(0L, oldestAgeRaw);

                Long expiredRaw = jdbc.queryForObject(
                        "SELECT count(*) FROM events WHERE status = 'PROCESSING' AND lease_expires_at < now()",
                        Long.class);
                long freshOverdueLeases = expiredRaw == null ? 0L : expiredRaw;

                final long[] circuitCounts = new long[2];
                jdbc.query("SELECT state, count(*) AS n FROM circuit_breaker_states GROUP BY state", rs -> {
                    String state = rs.getString("state");
                    long n = rs.getLong("n");
                    if ("OPEN".equals(state)) {
                        circuitCounts[0] = n;
                    } else if ("HALF_OPEN".equals(state)) {
                        circuitCounts[1] = n;
                    }
                });

                this.snapshot = new DbSnapshot(
                        Map.copyOf(freshCounts),
                        freshOldestAge,
                        freshOverdueLeases,
                        circuitCounts[0],
                        circuitCounts[1]);
                lastSnapshotSuccessEpochSeconds.set(Instant.now().getEpochSecond());

                long recoveredFrom = consecutiveSnapshotFailures.getAndSet(0);
                if (recoveredFrom > 0) {
                    log.info("Database metrics snapshot refresh recovered after {} consecutive failure(s)", recoveredFrom);
                }
            } catch (DataAccessException ex) {
                long failures = consecutiveSnapshotFailures.incrementAndGet();
                safeRun("snapshot-error-counter", () -> {
                    if (registry != null) {
                        Counter.builder("pulsepipe.metrics.snapshot.errors")
                                .description("Total failures encountered while refreshing database metrics snapshots")
                                .register(registry)
                                .increment();
                    }
                });
                if (failures == 1 || failures % 12 == 0) {
                    log.warn("Failed to refresh database metrics snapshot ({} consecutive failure(s)): {}",
                            failures, ex.getMessage());
                } else {
                    log.debug("Failed to refresh database metrics snapshot (failure #{}): {}", failures, ex.getMessage());
                }
            }
        }
    }

    /** Executes a metric update after the current DB transaction commits, or immediately if no tx sync is active. */
    public void recordAfterCommit(Runnable action) {
        if (action == null) {
            return;
        }
        try {
            if (TransactionSynchronizationManager.isSynchronizationActive()) {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        safeRun("after-commit", action);
                    }
                });
            } else {
                safeRun("immediate", action);
            }
        } catch (RuntimeException ex) {
            logMetricFailure("recordAfterCommit", ex);
        }
    }

    public void recordIngestion(String outcome) {
        if (registry == null) return;
        safeRun("pulsepipe.events.ingested", () -> Counter.builder("pulsepipe.events.ingested")
                .description("Event ingestion outcomes")
                .tag("outcome", safeToken(outcome, "unknown"))
                .register(registry)
                .increment());
    }

    public void recordRateLimitRejected(String endpoint) {
        if (registry == null) return;
        safeRun("pulsepipe.rate.limit.rejected", () -> Counter.builder("pulsepipe.rate.limit.rejected")
                .description("Requests rejected by token-bucket rate limits")
                .tag("endpoint", safeToken(endpoint, "unknown"))
                .register(registry)
                .increment());
    }

    public void recordDelivery(String destination, DestinationMode mode, String outcome, Duration duration) {
        if (registry == null) return;
        safeRun("pulsepipe.deliveries", () -> {
            String destTag = boundDestination(destination);
            String modeTag = mode == null ? "UNKNOWN" : mode.name();
            Counter.builder("pulsepipe.deliveries")
                    .description("Event delivery processing outcomes by destination, mode, and outcome")
                    .tag("destination", destTag)
                    .tag("mode", modeTag)
                    .tag("outcome", safeToken(outcome, "unknown"))
                    .register(registry)
                    .increment();
            if (duration != null && !duration.isNegative()) {
                Timer.builder("pulsepipe.delivery.duration")
                        .description("Event handler delivery execution latency")
                        .tag("destination", destTag)
                        .tag("mode", modeTag)
                        .register(registry)
                        .record(duration);
            }
        });
    }

    public void recordWebhookHttpResponse(String destination, String statusClass) {
        if (registry == null) return;
        safeRun("pulsepipe.webhook.http.responses", () -> Counter.builder("pulsepipe.webhook.http.responses")
                .description("Outbound HTTP webhook response and transport error classifications")
                .tag("destination", boundDestination(destination))
                .tag("status_class", safeToken(statusClass, "other"))
                .register(registry)
                .increment());
    }

    public void recordRetryScheduled(String destination) {
        if (registry == null) return;
        safeRun("pulsepipe.retries.scheduled", () -> Counter.builder("pulsepipe.retries.scheduled")
                .description("Automatic retries scheduled after transient or unknown failures")
                .tag("destination", boundDestination(destination))
                .register(registry)
                .increment());
    }

    public void recordDlqEntered(String destination, EventStatus terminalStatus) {
        if (registry == null) return;
        safeRun("pulsepipe.dlq.entered", () -> {
            String statusTag = terminalStatus == null ? "DEAD_LETTER" : terminalStatus.name();
            Counter.builder("pulsepipe.dlq.entered")
                    .description("Events routed to terminal failure queues (DEAD_LETTER, QUARANTINED, FAILED)")
                    .tag("destination", boundDestination(destination))
                    .tag("status", statusTag)
                    .register(registry)
                    .increment();
        });
    }

    public void recordLeaseExpired(String destination) {
        if (registry == null) return;
        safeRun("pulsepipe.leases.expired", () -> Counter.builder("pulsepipe.leases.expired")
                .description("Processing leases recovered after worker timeout or crash")
                .tag("destination", boundDestination(destination))
                .register(registry)
                .increment());
    }

    public void recordCircuitTransition(String destination, CircuitState from, CircuitState to) {
        if (registry == null) return;
        safeRun("pulsepipe.circuit.transitions", () -> Counter.builder("pulsepipe.circuit.transitions")
                .description("Circuit breaker state transitions")
                .tag("destination", boundDestination(destination))
                .tag("from", from == null ? "UNKNOWN" : from.name())
                .tag("to", to == null ? "UNKNOWN" : to.name())
                .register(registry)
                .increment());
    }

    public void recordCircuitProbe(String destination, String outcome) {
        if (registry == null) return;
        safeRun("pulsepipe.circuit.probes", () -> Counter.builder("pulsepipe.circuit.probes")
                .description("HALF_OPEN circuit breaker probe outcomes")
                .tag("destination", boundDestination(destination))
                .tag("outcome", safeToken(outcome, "unknown"))
                .register(registry)
                .increment());
    }

    private void safeRun(String metricName, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException ex) {
            logMetricFailure(metricName, ex);
        }
    }

    private void logMetricFailure(String metricName, RuntimeException ex) {
        long errors = metricRecordErrors.incrementAndGet();
        if (errors == 1 || errors % 100 == 0) {
            log.warn("Metric recording error for '{}' (error #{}); ignoring to protect business flow: {}",
                    metricName, errors, ex.getMessage());
        } else {
            log.debug("Metric recording error for '{}': {}", metricName, ex.getMessage());
        }
    }

    private record DbSnapshot(
            Map<EventStatus, Long> queueDepth,
            long oldestPendingAgeSeconds,
            long overdueLeases,
            long openCircuits,
            long halfOpenCircuits) {
        static DbSnapshot empty() {
            Map<EventStatus, Long> counts = new EnumMap<>(EventStatus.class);
            for (EventStatus s : TRACKED_STATUSES) {
                counts.put(s, 0L);
            }
            return new DbSnapshot(Map.copyOf(counts), 0L, 0L, 0L, 0L);
        }
    }

    private double activeWorkersCount() {
        if (workers == null) return 0;
        return workers.snapshot().stream().filter(w -> !"STOPPED".equals(w.state())).count();
    }

    private double healthyWorkersCount() {
        if (workers == null) return 0;
        return workers.snapshot().stream().filter(WorkerRegistry.WorkerSnapshot::healthy).count();
    }

    String boundDestination(String destination) {
        String clean = safeDestination(destination);
        if ("unknown".equals(clean) || "other".equals(clean) || trackedDestinations.contains(clean)) {
            return clean;
        }
        synchronized (trackedDestinations) {
            if (trackedDestinations.contains(clean)) {
                return clean;
            }
            if (trackedDestinations.size() < maxTrackedDestinations) {
                trackedDestinations.add(clean);
                return clean;
            }
            return "other";
        }
    }

    static String safeDestination(String destination) {
        if (destination == null || destination.isBlank()) {
            return "unknown";
        }
        String clean = destination.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "_");
        return clean.length() > 64 ? clean.substring(0, 64) : clean;
    }

    private static String safeToken(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        String clean = value.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_]", "_");
        return clean.length() > 32 ? clean.substring(0, 32) : clean;
    }
}
