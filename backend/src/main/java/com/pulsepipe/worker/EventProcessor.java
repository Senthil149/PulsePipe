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
import com.pulsepipe.recovery.Classification;
import com.pulsepipe.recovery.FailureClassifier;
import com.pulsepipe.repository.DestinationRepository;
import com.pulsepipe.repository.EventStateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

import java.time.Instant;

/**
 * Processes one claimed event. Ordering is deliberate:
 * renew lease → circuit permit → run handler (NO transaction open) → record outcome (short transaction)
 * → update circuit breaker.
 */
@Component
public class EventProcessor {
    private static final Logger log = LoggerFactory.getLogger(EventProcessor.class);

    private final EventStateRepository state;
    private final CircuitBreakerService circuit;
    private final HandlerRegistry handlers;
    private final DeliveryExecutor executor;
    private final FailureClassifier classifier;
    private final ProcessingOutcomeService outcomes;
    private final ApplicationEventPublisher publisher;
    private final DestinationRepository destinations;
    private final long leaseSeconds;

    public EventProcessor(EventStateRepository state, CircuitBreakerService circuit, HandlerRegistry handlers,
                          DeliveryExecutor executor, FailureClassifier classifier, ProcessingOutcomeService outcomes,
                          ApplicationEventPublisher publisher, PulsePipeProperties props) {
        this(state, circuit, handlers, executor, classifier, outcomes, publisher, props, null);
    }

    @Autowired
    public EventProcessor(EventStateRepository state, CircuitBreakerService circuit, HandlerRegistry handlers,
                          DeliveryExecutor executor, FailureClassifier classifier, ProcessingOutcomeService outcomes,
                          ApplicationEventPublisher publisher, PulsePipeProperties props,
                          DestinationRepository destinations) {
        this.state = state;
        this.circuit = circuit;
        this.handlers = handlers;
        this.executor = executor;
        this.classifier = classifier;
        this.outcomes = outcomes;
        this.publisher = publisher;
        this.destinations = destinations;
        this.leaseSeconds = props.worker().leaseSeconds();
    }

    public Result process(ClaimedEvent event, String workerId) {
        if (!state.renewLease(event.id(), workerId, leaseSeconds)) {
            return Result.SKIPPED;
        }
        CircuitPermit permit = circuit.acquire(event.destination());
        if (!permit.allowed()) {
            state.release(event.id(), workerId, 1000);
            return Result.DEFERRED;
        }
        publisher.publishEvent(PipelineSignal.event("PROCESSING", event.eventId(), event.eventType(), event.destination(),
                "PROCESSING", event.attemptType() + " attempt " + event.attemptNumber() + (permit.probe() ? " (half-open probe)" : "")));

        Instant started = Instant.now();
        DeliveryResult result = null;
        Classification failure = null;
        try {
            EventContext ctx = new EventContext(event.eventId(), event.tenantId(), event.eventType(), event.destination(),
                    event.payload(), event.attemptNumber());
            Destination webhookDest = resolveWebhookDestination(event.destination());
            if (webhookDest != null) {
                // Allow a slight cushion over the socket responseTimeout while DeliveryExecutor enforces the lease-safe cap.
                result = executor.execute(handlers.get(event.eventType()), ctx, webhookDest.getTimeoutMs() + 150L);
            } else {
                result = executor.execute(handlers.get(event.eventType()), ctx);
            }
        } catch (Exception ex) {
            failure = classifier.classify(ex);
        }
        Instant finished = Instant.now();

        try {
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
        } catch (RuntimeException ex) {
            if (permit.probe()) {
                circuit.releaseProbe(event.destination());
            }
            // The event stays PROCESSING and is recovered when its lease expires: never silently lost.
            log.error("Could not record outcome for event {}; it will be recovered after lease expiry", event.eventId(), ex);
            return Result.ERROR;
        }
    }

    private Destination resolveWebhookDestination(String destinationCode) {
        if (destinations == null) {
            return null;
        }
        return destinations.findById(destinationCode)
                .filter(d -> d.getMode() == DestinationMode.WEBHOOK)
                .orElse(null);
    }

    public enum Result { PROCESSED, FAILED, DEFERRED, SKIPPED, ERROR }
}
