package com.pulsepipe.scheduler;

import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.audit.AuditService;
import com.pulsepipe.circuitbreaker.CircuitBreakerService;
import com.pulsepipe.entity.AttemptOutcome;
import com.pulsepipe.entity.EventAttempt;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.monitoring.PulsePipeMetrics;
import com.pulsepipe.repository.EventAttemptRepository;
import com.pulsepipe.repository.EventStateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.lang.Nullable;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Recovers events stuck in PROCESSING whose lease expired: the owning worker crashed, the JVM was
 * killed, or the instance lost its database connection. Runs on every instance; SKIP LOCKED in the
 * recovery query keeps instances from fighting over the same rows.
 */
@Component
public class LeaseRecoveryScheduler {
    private static final Logger log = LoggerFactory.getLogger(LeaseRecoveryScheduler.class);
    static final int MAX_EXTRA_ATTEMPTS = 5;

    private final EventStateRepository state;
    private final EventAttemptRepository attempts;
    private final CircuitBreakerService circuitBreaker;
    private final AuditService audit;
    private final ApplicationEventPublisher publisher;
    private final PulsePipeMetrics metrics;

    public LeaseRecoveryScheduler(EventStateRepository state, EventAttemptRepository attempts,
                                  CircuitBreakerService circuitBreaker, AuditService audit,
                                  ApplicationEventPublisher publisher) {
        this(state, attempts, circuitBreaker, audit, publisher, null);
    }

    @Autowired
    public LeaseRecoveryScheduler(EventStateRepository state, EventAttemptRepository attempts,
                                  CircuitBreakerService circuitBreaker, AuditService audit,
                                  ApplicationEventPublisher publisher,
                                  @Nullable PulsePipeMetrics metrics) {
        this.state = state;
        this.attempts = attempts;
        this.circuitBreaker = circuitBreaker;
        this.audit = audit;
        this.publisher = publisher;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelayString = "${pulsepipe.worker.lease-recovery-interval-ms:5000}", initialDelay = 1000)
    @Transactional
    public int recover() {
        List<EventStateRepository.ExpiredLease> expired = state.recoverExpiredLeases(MAX_EXTRA_ATTEMPTS);
        Instant now = Instant.now();
        for (EventStateRepository.ExpiredLease lease : expired) {
            if (lease.circuitProbe()) {
                // Immediately release leaked HALF_OPEN probe permit inside the same recovery transaction.
                circuitBreaker.releaseProbe(lease.destination());
            }
            String decision = lease.newStatus() == EventStatus.DEAD_LETTER
                    ? "Lease expired repeatedly – dead-lettered to stop a possible poison message"
                    : "Processing lease expired (worker stopped or crashed) – event returned to the queue without consuming a retry";
            // No collision with the original worker's attempt row: its guarded update fails once the
            // row is no longer PROCESSING/locked_by it, and it then skips inserting its attempt.
            attempts.save(new EventAttempt(lease.id(), lease.attemptNumber(), lease.attemptType(), "lease-recovery",
                    lease.startedAt(), now, AttemptOutcome.LEASE_EXPIRED).decision(decision));
            audit.record("system:lease-recovery", "LEASE_RECOVERED", "Event", lease.eventId(),
                    Map.of("attempt", lease.attemptNumber(), "newStatus", lease.newStatus().name()));
            publisher.publishEvent(PipelineSignal.event(lease.newStatus() == EventStatus.DEAD_LETTER ? "DEAD_LETTER" : "REPLAY_QUEUED",
                    lease.eventId(), lease.eventType(), lease.destination(), lease.newStatus().name(), decision));
        }
        if (metrics != null && !expired.isEmpty()) {
            List<EventStateRepository.ExpiredLease> recoveredSnapshot = List.copyOf(expired);
            metrics.recordAfterCommit(() -> {
                for (EventStateRepository.ExpiredLease lease : recoveredSnapshot) {
                    metrics.recordLeaseExpired(lease.destination());
                    if (lease.newStatus() == EventStatus.DEAD_LETTER) {
                        metrics.recordDlqEntered(lease.destination(), EventStatus.DEAD_LETTER);
                    }
                }
            });
        }
        if (!expired.isEmpty()) {
            log.warn("Recovered {} event(s) with expired processing leases", expired.size());
        }
        return expired.size();
    }
}
