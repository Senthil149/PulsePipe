package com.pulsepipe.circuitbreaker;

import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.audit.AuditService;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.ActionMode;
import com.pulsepipe.entity.CircuitState;
import com.pulsepipe.entity.RecoveryActionStatus;
import com.pulsepipe.monitoring.PulsePipeMetrics;
import com.pulsepipe.recovery.IncidentService;
import com.pulsepipe.recovery.PlaybookEngine;
import com.pulsepipe.recovery.PlaybookRegistry;
import com.pulsepipe.recovery.RecoveryActionService;
import com.pulsepipe.repository.EventStateRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;
import java.util.Optional;

/**
 * Runs the self-healing playbooks attached to circuit transitions:
 * DESTINATION_UNAVAILABLE on CLOSED->OPEN and DESTINATION_RECOVERED on HALF_OPEN->CLOSED.
 */
@Component
public class CircuitTransitionHandler {
    private static final Logger log = LoggerFactory.getLogger(CircuitTransitionHandler.class);
    private static final String ACTOR = "system:circuit-breaker";

    private final RecoveryActionService actions;
    private final IncidentService incidents;
    private final EventStateRepository events;
    private final PlaybookEngine engine;
    private final AuditService audit;
    private final ApplicationEventPublisher publisher;
    private final PulsePipeProperties props;
    private final PulsePipeMetrics metrics;

    public CircuitTransitionHandler(RecoveryActionService actions, IncidentService incidents, EventStateRepository events,
                                    PlaybookEngine engine, AuditService audit, ApplicationEventPublisher publisher,
                                    PulsePipeProperties props) {
        this(actions, incidents, events, engine, audit, publisher, props, null);
    }

    @Autowired
    public CircuitTransitionHandler(RecoveryActionService actions, IncidentService incidents, EventStateRepository events,
                                    PlaybookEngine engine, AuditService audit, ApplicationEventPublisher publisher,
                                    PulsePipeProperties props, @Nullable PulsePipeMetrics metrics) {
        this.actions = actions;
        this.incidents = incidents;
        this.events = events;
        this.engine = engine;
        this.audit = audit;
        this.publisher = publisher;
        this.props = props;
        this.metrics = metrics;
    }

    @Transactional
    public void onTransition(CircuitTransition t) {
        log.info("Circuit {}: {} -> {} ({})", t.destination(), t.from(), t.to(), t.reason());
        if (metrics != null) {
            metrics.recordAfterCommit(() -> metrics.recordCircuitTransition(t.destination(), t.from(), t.to()));
        }
        audit.record(ACTOR, "CIRCUIT_" + t.to(), "Circuit", t.destination(),
                Map.of("from", t.from().name(), "to", t.to().name(), "reason", t.reason()));
        publisher.publishEvent(PipelineSignal.system("CIRCUIT", t.destination(),
                t.from() + " → " + t.to() + ": " + t.reason(), Map.of("from", t.from().name(), "to", t.to().name())));

        if (t.to() == CircuitState.OPEN) {
            long incidentId = incidents.recordCircuitOpened(t.destination(), t.reason());
            long waiting = events.countWaitingFor(t.destination());
            actions.recordCompleted(PlaybookRegistry.DESTINATION_UNAVAILABLE, "OPEN_CIRCUIT", ActionMode.AUTOMATIC,
                    RecoveryActionStatus.COMPLETED, t.destination(), t.destination(), null, incidentId,
                    Map.of("from", t.from().name()), t.reason(),
                    "Circuit opened; delivery to " + t.destination() + " paused. " + waiting + " queued event(s) held safely.",
                    (int) waiting, ACTOR);
        } else if (t.to() == CircuitState.CLOSED) {
            Long incidentId = incidents.resolveCircuitIncident(t.destination());
            Optional<String> blocked = engine.guardrailViolation(PlaybookRegistry.DESTINATION_RECOVERED, t.destination());
            if (blocked.isPresent()) {
                actions.recordCompleted(PlaybookRegistry.DESTINATION_RECOVERED, "RESUME_EVENTS", ActionMode.AUTOMATIC,
                        RecoveryActionStatus.SKIPPED, t.destination(), t.destination(), null, incidentId, Map.of(),
                        t.reason(), "Not executed: " + blocked.get() + ". Waiting events resume on their normal retry schedule.", 0, ACTOR);
                return;
            }
            int rate = props.circuit().resumeRatePerSecond();
            int resumed = events.resumeDestination(t.destination(), rate, 5000);
            actions.recordCompleted(PlaybookRegistry.DESTINATION_RECOVERED, "RESUME_EVENTS", ActionMode.AUTOMATIC,
                    RecoveryActionStatus.COMPLETED, t.destination(), t.destination(), null, incidentId,
                    Map.of("ratePerSecond", rate), t.reason(),
                    "Destination recovered; " + resumed + " waiting event(s) released at up to " + rate + "/s.", resumed, ACTOR);
        }
    }
}
