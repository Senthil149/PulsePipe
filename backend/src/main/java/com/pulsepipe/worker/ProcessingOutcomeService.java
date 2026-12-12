package com.pulsepipe.worker;

import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.audit.AuditService;
import com.pulsepipe.entity.*;
import com.pulsepipe.monitoring.PulsePipeMetrics;
import com.pulsepipe.recovery.*;
import com.pulsepipe.repository.EventAttemptRepository;
import com.pulsepipe.repository.EventStateRepository;
import com.pulsepipe.util.Text;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Map;

/**
 * Records the result of one processing attempt in a single short transaction: the guarded state
 * update, the attempt row, and any recovery action/incident. No network calls happen in here.
 */
@Service
public class ProcessingOutcomeService {
    private static final Logger log = LoggerFactory.getLogger(ProcessingOutcomeService.class);

    private final EventStateRepository state;
    private final EventAttemptRepository attempts;
    private final PlaybookEngine engine;
    private final RecoveryActionService actions;
    private final IncidentService incidents;
    private final ApplicationEventPublisher publisher;
    private final AuditService audit;
    private final PulsePipeMetrics metrics;

    public ProcessingOutcomeService(EventStateRepository state, EventAttemptRepository attempts, PlaybookEngine engine,
                                    RecoveryActionService actions, IncidentService incidents,
                                    ApplicationEventPublisher publisher, AuditService audit) {
        this(state, attempts, engine, actions, incidents, publisher, audit, null);
    }

    @Autowired
    public ProcessingOutcomeService(EventStateRepository state, EventAttemptRepository attempts, PlaybookEngine engine,
                                    RecoveryActionService actions, IncidentService incidents,
                                    ApplicationEventPublisher publisher, AuditService audit,
                                    @Nullable PulsePipeMetrics metrics) {
        this.state = state;
        this.attempts = attempts;
        this.engine = engine;
        this.actions = actions;
        this.incidents = incidents;
        this.publisher = publisher;
        this.audit = audit;
        this.metrics = metrics;
    }

    @Transactional
    public boolean recordSuccess(ClaimedEvent e, String workerId, Instant started, Instant finished, String detail) {
        if (!state.markProcessed(e.id(), workerId)) {
            log.warn("Lease lost for event {} before success could be recorded; result discarded (another worker owns it)", e.eventId());
            return false;
        }
        boolean recovered = e.attemptNumber() > 1;
        String decision = recovered
                ? "Recovered on attempt " + e.attemptNumber() + " (" + e.attemptType() + ")"
                : null;
        attempts.save(new EventAttempt(e.id(), e.attemptNumber(), e.attemptType(), workerId, started, finished,
                AttemptOutcome.SUCCESS).decision(decision));
        publisher.publishEvent(PipelineSignal.event(recovered ? "RECOVERED" : "PROCESSED", e.eventId(), e.eventType(),
                e.destination(), "PROCESSED", Text.truncate(detail, 200)));
        return true;
    }

    @Transactional
    public FailureDecision recordFailure(ClaimedEvent e, String workerId, Instant started, Instant finished, Classification c) {
        FailureDecision d = engine.decide(e, c);
        if (!state.markFailure(e.id(), workerId, d.newStatus(), d.newRetryCount(), d.retryDelayMs(),
                Text.truncate(c.errorMessage(), 2000), c.category(), c.code())) {
            log.warn("Lease lost for event {} before failure could be recorded; result discarded", e.eventId());
            return null;
        }
        attempts.save(new EventAttempt(e.id(), e.attemptNumber(), e.attemptType(), workerId, started, finished,
                AttemptOutcome.FAILURE).failure(c.category(), c.code(), Text.truncate(c.errorMessage(), 2000), c.reason(), d.explanation()));

        if (d.newStatus() == EventStatus.RETRY_SCHEDULED) {
            if (metrics != null) {
                metrics.recordAfterCommit(() -> metrics.recordRetryScheduled(e.destination()));
            }
        } else {
            if (metrics != null) {
                metrics.recordAfterCommit(() -> metrics.recordDlqEntered(e.destination(), d.newStatus()));
            }
            Long incidentId = d.openIncident()
                    ? incidents.recordEventFailure(e.destination(), e.eventType(), c, d.newStatus().name())
                    : null;
            String actionType = switch (d.newStatus()) {
                case QUARANTINED -> "QUARANTINE";
                case DEAD_LETTER -> "MOVE_TO_DLQ";
                default -> "MARK_FAILED";
            };
            actions.recordCompleted(d.playbookCode(), actionType, ActionMode.AUTOMATIC, RecoveryActionStatus.COMPLETED,
                    e.eventId().toString(), e.destination(), e.id(), incidentId,
                    Map.of("failureCode", c.code().name(), "attempt", e.attemptNumber()),
                    c.reason(), d.explanation(), 1, "system:playbook-engine");
            audit.record("system:playbook-engine", "EVENT_" + d.newStatus(), "Event", e.eventId(),
                    Map.of("failureCode", c.code().name(), "playbook", d.playbookCode()));
        }
        String stage = d.newStatus() == EventStatus.RETRY_SCHEDULED ? "RETRY_SCHEDULED" : d.newStatus().name();
        publisher.publishEvent(PipelineSignal.event(stage, e.eventId(), e.eventType(), e.destination(),
                d.newStatus().name(), c.code() + ": " + Text.truncate(d.explanation(), 200)));
        return d;
    }
}
