package com.pulsepipe.service;

import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.audit.AuditService;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.dto.RecoveryDtos;
import com.pulsepipe.entity.*;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.recovery.PlaybookEngine;
import com.pulsepipe.recovery.PlaybookRegistry;
import com.pulsepipe.recovery.RecoveryActionService;
import com.pulsepipe.repository.EventRepository;
import com.pulsepipe.repository.EventStateRepository;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.worker.WorkSignal;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Manual retry, single-event replay and bulk replay. A replay keeps the original event id and
 * full attempt history; it is a new attempt of type REPLAY / MANUAL_RETRY / BULK_REPLAY with a fresh
 * retry budget. Because the event id doubles as the downstream idempotency key, a destination that
 * already applied an earlier delivery can ignore the replay.
 */
@Service
public class ReplayService {
    private static final EnumSet<EventStatus> RETRYABLE = EnumSet.of(EventStatus.DEAD_LETTER, EventStatus.FAILED,
            EventStatus.QUARANTINED, EventStatus.RETRY_SCHEDULED);
    /**
     * Transaction-scoped PostgreSQL advisory lock serializing single/bulk replay approval checks
     * across instances so concurrent requests cannot file duplicate pending bulk-replay approvals
     * or bypass pending-approval checks before commit.
     */
    private static final long REPLAY_APPROVAL_LOCK_KEY = 771_234_001L;

    private final EventRepository events;
    private final EventStateRepository state;
    private final RecoveryActionService actions;
    private final ApprovalService approvals;
    private final AuditService audit;
    private final ApplicationEventPublisher publisher;
    private final WorkSignal workSignal;
    private final PulsePipeProperties props;
    private final JdbcTemplate jdbc;
    private final PlaybookEngine engine;

    public ReplayService(EventRepository events, EventStateRepository state, RecoveryActionService actions,
                         ApprovalService approvals, AuditService audit, ApplicationEventPublisher publisher,
                         WorkSignal workSignal, PulsePipeProperties props, JdbcTemplate jdbc, PlaybookEngine engine) {
        this.events = events;
        this.state = state;
        this.actions = actions;
        this.approvals = approvals;
        this.audit = audit;
        this.publisher = publisher;
        this.workSignal = workSignal;
        this.props = props;
        this.jdbc = jdbc;
        this.engine = engine;
    }

    /** Retry one event now. Allowed for operators without approval: the blast radius is a single event. */
    @Transactional
    public RecoveryDtos.OperationResult retryOne(UUID eventId, String reason, boolean replay) {
        acquireReplayCoordinationLock();
        Event e = events.findByEventIdForUpdate(eventId).orElseThrow(() -> ApiException.notFound("Event"));
        EnumSet<EventStatus> allowed = replay ? EnumSet.copyOf(EventStatus.REPLAYABLE) : RETRYABLE;
        if (!allowed.contains(e.getStatus())) {
            throw ApiException.conflict("NOT_RETRYABLE", "Event in status " + e.getStatus() + " cannot be "
                    + (replay ? "replayed" : "retried") + "; allowed: " + allowed);
        }
        findPendingBulkReplayApproval(List.of(eventId)).ifPresent(approvalId -> {
            throw ApiException.conflict("REPLAY_ALREADY_PENDING",
                    "Event already has a pending bulk replay approval (#" + approvalId + "); approve or reject it first");
        });
        String actor = CurrentActor.name();
        AttemptType type = replay ? AttemptType.REPLAY : AttemptType.MANUAL_RETRY;
        List<Long> requeued = state.requeue(List.of(e.getId()), allowed, type, actor);
        if (requeued.isEmpty()) {
            throw ApiException.conflict("CONCURRENT_MODIFICATION", "Event changed state concurrently; reload and try again");
        }
        RecoveryAction action = actions.recordCompleted(null, type.name(), ActionMode.MANUAL, RecoveryActionStatus.COMPLETED,
                eventId.toString(), e.getDestination(), e.getId(), null, Map.of("previousStatus", e.getStatus().name()),
                reason == null || reason.isBlank() ? "Manual " + type.name().toLowerCase() + " requested" : reason,
                "Event re-queued from " + e.getStatus() + " with a fresh retry budget", 1, actor);
        audit.record(actor, "EVENT_" + type.name(), "Event", eventId, Map.of("previousStatus", e.getStatus().name()));
        publisher.publishEvent(PipelineSignal.event("REPLAY_QUEUED", eventId, e.getEventType(), e.getDestination(),
                "PENDING", type + " by " + actor));
        workSignal.notifyWork();
        return new RecoveryDtos.OperationResult("Event queued for " + type.name().toLowerCase().replace('_', ' '),
                action.getId(), null, 1);
    }

    /**
     * Bulk replay never runs directly: it resolves the exact event set now (so the approver sees
     * precisely what will be replayed) and files an approval request.
     */
    @Transactional
    public RecoveryDtos.OperationResult requestBulkReplay(RecoveryDtos.BulkReplayRequest req) {
        acquireReplayCoordinationLock();
        List<UUID> ids = resolveTargets(req);
        if (ids.isEmpty()) {
            throw ApiException.unprocessable("NOTHING_TO_REPLAY", "No replayable events match the request", List.of());
        }
        findPendingBulkReplayApproval(ids).ifPresent(existingId -> {
            throw ApiException.conflict("DUPLICATE_REPLAY_REQUEST",
                    "One or more selected events already have a pending bulk replay approval (#" + existingId + ")");
        });
        engine.guardrailViolation(PlaybookRegistry.DLQ_BULK_REPLAY, null).ifPresent(v -> {
            throw ApiException.conflict("PLAYBOOK_GUARDRAIL", "Bulk replay blocked: " + v);
        });
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("eventIds", ids.stream().map(UUID::toString).toList());
        params.put("count", ids.size());
        Map<String, Object> filter = new LinkedHashMap<>();
        if (req.status() != null) filter.put("status", req.status());
        if (req.eventType() != null) filter.put("eventType", req.eventType());
        if (req.destination() != null) filter.put("destination", req.destination());
        if (req.failureCode() != null) filter.put("failureCode", req.failureCode());
        params.put("filter", filter);
        RecoveryApproval approval = approvals.request(PlaybookRegistry.DLQ_BULK_REPLAY, "BULK_REPLAY",
                req.destination(), params, req.reason(), ids.size());
        return new RecoveryDtos.OperationResult("Bulk replay of " + ids.size() + " event(s) is awaiting administrator approval",
                approval.getAction().getId(), approval.getId(), ids.size());
    }

    private List<UUID> resolveTargets(RecoveryDtos.BulkReplayRequest req) {
        int max = props.approval().maxBulkReplaySize();
        if (req.eventIds() != null && !req.eventIds().isEmpty()) {
            if (req.eventIds().size() > max) {
                throw ApiException.unprocessable("BULK_TOO_LARGE", "At most " + max + " events per bulk replay", List.of());
            }
            return events.findByEventIdIn(req.eventIds()).stream()
                    .filter(e -> EventStatus.REPLAYABLE.contains(e.getStatus())).map(Event::getEventId).toList();
        }
        StringBuilder sql = new StringBuilder("SELECT event_id FROM events WHERE status IN ");
        List<Object> args = new ArrayList<>();
        if (req.status() != null && !req.status().isBlank()) {
            List<EventStatus> statuses = Arrays.stream(req.status().split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .map(s -> {
                        try {
                            EventStatus parsed = EventStatus.valueOf(s.toUpperCase());
                            if (!EventStatus.REPLAYABLE.contains(parsed)) {
                                throw ApiException.badRequest("INVALID_FILTER", "Only DEAD_LETTER, FAILED or QUARANTINED events can be bulk replayed");
                            }
                            return parsed;
                        } catch (IllegalArgumentException ex) {
                            throw ApiException.badRequest("INVALID_FILTER", "Unknown status " + s);
                        }
                    })
                    .distinct()
                    .toList();
            if (statuses.isEmpty()) {
                sql.append("('DEAD_LETTER')");
            } else {
                sql.append("(").append(String.join(",", Collections.nCopies(statuses.size(), "?"))).append(")");
                statuses.forEach(s -> args.add(s.name()));
            }
        } else {
            sql.append("('DEAD_LETTER')");
        }
        if (req.eventType() != null && !req.eventType().isBlank()) { sql.append(" AND event_type = ?"); args.add(req.eventType()); }
        if (req.destination() != null && !req.destination().isBlank()) { sql.append(" AND destination = ?"); args.add(req.destination()); }
        if (req.failureCode() != null && !req.failureCode().isBlank()) { sql.append(" AND failure_code = ?"); args.add(req.failureCode()); }
        sql.append(" ORDER BY updated_at LIMIT ?");
        args.add(max);
        return jdbc.queryForList(sql.toString(), UUID.class, args.toArray());
    }

    private Optional<Long> findPendingBulkReplayApproval(Collection<UUID> eventIds) {
        if (eventIds.isEmpty()) {
            return Optional.empty();
        }
        String[] uuids = eventIds.stream().map(UUID::toString).toArray(String[]::new);
        List<Long> existing = jdbc.queryForList("""
                SELECT p.id
                  FROM recovery_approvals p
                  JOIN recovery_actions a ON a.id = p.recovery_action_id
                 WHERE p.decision IS NULL
                   AND p.expires_at > now()
                   AND a.action_type = 'BULK_REPLAY'
                   AND EXISTS (
                       SELECT 1 FROM jsonb_array_elements_text(coalesce(a.parameters->'eventIds', '[]'::jsonb)) AS elem
                        WHERE elem = ANY (?)
                   )
                 ORDER BY p.id DESC
                 LIMIT 1
                """, Long.class, (Object) uuids);
        return existing.stream().findFirst();
    }

    private void acquireReplayCoordinationLock() {
        jdbc.queryForObject("SELECT pg_advisory_xact_lock(?)", Object.class, REPLAY_APPROVAL_LOCK_KEY);
    }
}
