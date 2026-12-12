package com.pulsepipe.worker;

import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.circuitbreaker.CircuitBreakerService;
import com.pulsepipe.circuitbreaker.CircuitPermit;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.Destination;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.integration.DeliveryResult;
import com.pulsepipe.integration.EventContext;
import com.pulsepipe.integration.HandlerRegistry;
import com.pulsepipe.monitoring.PulsePipeMetrics;
import com.pulsepipe.recovery.Classification;
import com.pulsepipe.recovery.FailureClassifier;
import com.pulsepipe.repository.DestinationRepository;
import com.pulsepipe.repository.EventStateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;

/**
 * Processes one claimed event. Ordering is deliberate:
 * atomic lease verify + circuit permit (with probe flag) → remaining-lease check → run handler (NO transaction open)
 * → record outcome + update circuit breaker atomically in one short transaction.
 */
@Component
public class EventProcessor {
    private static final Logger log = LoggerFactory.getLogger(EventProcessor.class);
    private static final long MIN_DELIVERY_LEASE_MS = 350L;
    private static final long LEASE_RESERVE_MS = 250L;

    private final EventStateRepository state;
    private final CircuitBreakerService circuit;
    private final HandlerRegistry handlers;
    private final DeliveryExecutor executor;
    private final FailureClassifier classifier;
    private final ProcessingOutcomeService outcomes;
    private final ApplicationEventPublisher publisher;
    private final DestinationRepository destinations;
    private final TransactionTemplate txTemplate;
    private final PulsePipeMetrics metrics;
    private final long leaseSeconds;

    public EventProcessor(EventStateRepository state, CircuitBreakerService circuit, HandlerRegistry handlers,
                          DeliveryExecutor executor, FailureClassifier classifier, ProcessingOutcomeService outcomes,
                          ApplicationEventPublisher publisher, PulsePipeProperties props) {
        this(state, circuit, handlers, executor, classifier, outcomes, publisher, props, null, null, null);
    }

    @Autowired
    public EventProcessor(EventStateRepository state, CircuitBreakerService circuit, HandlerRegistry handlers,
                          DeliveryExecutor executor, FailureClassifier classifier, ProcessingOutcomeService outcomes,
                          ApplicationEventPublisher publisher, PulsePipeProperties props,
                          @Nullable DestinationRepository destinations,
                          @Nullable PlatformTransactionManager txManager,
                          @Nullable PulsePipeMetrics metrics) {
        this.state = state;
        this.circuit = circuit;
        this.handlers = handlers;
        this.executor = executor;
        this.classifier = classifier;
        this.outcomes = outcomes;
        this.publisher = publisher;
        this.destinations = destinations;
        this.txTemplate = txManager == null ? null : new TransactionTemplate(txManager);
        this.metrics = metrics;
        this.leaseSeconds = props.worker().leaseSeconds();
    }

    public Result process(ClaimedEvent event, String workerId) {
        // Atomically verify active lease, refresh it, acquire circuit permit, and set events.circuit_probe = true for probes.
        CircuitPermit permit = circuit.acquireForEvent(event.destination(), event.id(), workerId, leaseSeconds);
        if (!permit.allowed()) {
            if ("lease lost".equals(permit.reason())) {
                recordDeliveryMetric(event.destination(), null, "skipped", null);
                return Result.SKIPPED;
            }
            state.release(event.id(), workerId, 1000);
            recordDeliveryMetric(event.destination(), null, "deferred", null);
            return Result.DEFERRED;
        }

        // Guard against firing outbound HTTP after losing lease or with too little lease headroom left.
        long remainingMs = state.remainingLeaseMs(event.id(), workerId);
        if (remainingMs < MIN_DELIVERY_LEASE_MS) {
            if (permit.probe()) {
                circuit.releaseProbe(event.destination());
            }
            recordDeliveryMetric(event.destination(), null, "skipped", null);
            return Result.SKIPPED;
        }
        long leaseCappedBudgetMs = Math.max(100L, remainingMs - LEASE_RESERVE_MS);

        publisher.publishEvent(PipelineSignal.event("PROCESSING", event.eventId(), event.eventType(), event.destination(),
                "PROCESSING", event.attemptType() + " attempt " + event.attemptNumber() + (permit.probe() ? " (half-open probe)" : "")));

        Destination destConfig = resolveDestination(event.destination());
        DestinationMode destMode = destConfig == null ? null : destConfig.getMode();
        Instant started = Instant.now();
        DeliveryResult result = null;
        Classification failure = null;
        try {
            EventContext ctx = new EventContext(event.eventId(), event.tenantId(), event.eventType(), event.destination(),
                    event.payload(), event.attemptNumber());
            if (destConfig != null && destConfig.getMode() == DestinationMode.WEBHOOK) {
                long desiredMs = destConfig.getTimeoutMs() + 150L;
                result = executor.execute(handlers.get(event.eventType()), ctx, Math.min(desiredMs, leaseCappedBudgetMs));
            } else {
                long defaultTimeout = executor.clampToSafeTimeout(0);
                result = executor.execute(handlers.get(event.eventType()), ctx, Math.min(defaultTimeout, leaseCappedBudgetMs));
            }
        } catch (Exception ex) {
            failure = classifier.classify(ex);
        }
        Instant finished = Instant.now();
        Duration elapsed = Duration.between(started, finished);

        try {
            final DeliveryResult finalResult = result;
            final Classification finalFailure = failure;
            Result committed = executeOutcomeTransaction(() -> commitOutcome(event, workerId, permit, started, finished, finalResult, finalFailure));
            String outcomeTag = committed == Result.SKIPPED ? "skipped"
                    : finalFailure == null ? "success"
                    : switch (finalFailure.category()) {
                        case TRANSIENT -> "transient_failure";
                        case PERMANENT -> "permanent_failure";
                        default -> "unknown_failure";
                    };
            recordDeliveryMetric(event.destination(), destMode, outcomeTag, elapsed);
            return committed;
        } catch (RuntimeException ex) {
            if (permit.probe()) {
                circuit.releaseProbe(event.destination());
            }
            recordDeliveryMetric(event.destination(), destMode, "error", elapsed);
            // The event stays PROCESSING and is recovered when its lease expires: never silently lost.
            log.error("Could not record outcome for event {}; it will be recovered after lease expiry", event.eventId(), ex);
            return Result.ERROR;
        }
    }

    private void recordDeliveryMetric(String destination, DestinationMode mode, String outcome, Duration elapsed) {
        if (metrics != null) {
            try {
                metrics.recordDelivery(destination, mode, outcome, elapsed);
            } catch (RuntimeException ex) {
                log.debug("Ignoring metric failure for delivery outcome '{}': {}", outcome, ex.getMessage());
            }
        }
    }

    private Result executeOutcomeTransaction(java.util.function.Supplier<Result> work) {
        if (txTemplate == null) {
            return work.get();
        }
        Result r = txTemplate.execute(status -> work.get());
        return r == null ? Result.ERROR : r;
    }

    private Result commitOutcome(ClaimedEvent event, String workerId, CircuitPermit permit,
                                 Instant started, Instant finished, DeliveryResult result, Classification failure) {
        if (failure == null) {
            boolean recorded = outcomes.recordSuccess(event, workerId, started, finished, result.message());
            if (recorded) {
                circuit.onSuccess(event.destination(), permit.probe());
            } else if (permit.probe()) {
                circuit.releaseProbe(event.destination());
            }
            return recorded ? Result.PROCESSED : Result.SKIPPED;
        }
        boolean recorded = outcomes.recordFailure(event, workerId, started, finished, failure) != null;
        if (recorded) {
            if (failure.isTransient()) {
                circuit.onFailure(event.destination(), permit.probe(), true, failure.errorMessage());
            } else {
                circuit.onNeutral(event.destination(), permit.probe());
            }
        } else if (permit.probe()) {
            circuit.releaseProbe(event.destination());
        }
        return recorded ? Result.FAILED : Result.SKIPPED;
    }

    private Destination resolveDestination(String destinationCode) {
        if (destinations == null) {
            return null;
        }
        return destinations.findById(destinationCode).orElse(null);
    }

    public enum Result { PROCESSED, FAILED, DEFERRED, SKIPPED, ERROR }
}
