package com.pulsepipe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.dto.EventDtos;
import com.pulsepipe.entity.EventType;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.monitoring.PulsePipeMetrics;
import com.pulsepipe.security.AuthPrincipal;
import com.pulsepipe.util.Hashing;
import com.pulsepipe.util.Jsons;
import com.pulsepipe.worker.WorkSignal;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Validates and durably stores events. The HTTP response is only produced after the INSERT
 * has committed, so "202 Accepted" always means the event is in PostgreSQL.
 *
 * <p>Idempotency: {@code (tenant_id, idempotency_key)} is unique. Inserts use
 * {@code ON CONFLICT DO NOTHING}, which is race-free under concurrent submissions: the losing
 * request waits for the winner's commit and then reads the existing row.
 */
@Service
public class EventIngestionService {
    private static final String INSERT_SQL = """
            INSERT INTO events (event_id, tenant_id, event_type, payload, payload_hash, status, idempotency_key,
                                max_retries, priority, destination, source, created_at, updated_at)
            VALUES (?, ?, ?, ?::jsonb, ?, 'PENDING', ?, ?, ?, ?, ?, now(), now())
            ON CONFLICT (tenant_id, idempotency_key) DO NOTHING
            RETURNING created_at
            """;

    private final JdbcTemplate jdbc;
    private final EventTypeService eventTypes;
    private final PulsePipeProperties props;
    private final ApplicationEventPublisher publisher;
    private final WorkSignal workSignal;
    private final PulsePipeMetrics metrics;

    public EventIngestionService(JdbcTemplate jdbc, EventTypeService eventTypes, PulsePipeProperties props,
                                 ApplicationEventPublisher publisher, WorkSignal workSignal) {
        this(jdbc, eventTypes, props, publisher, workSignal, null);
    }

    @Autowired
    public EventIngestionService(JdbcTemplate jdbc, EventTypeService eventTypes, PulsePipeProperties props,
                                 ApplicationEventPublisher publisher, WorkSignal workSignal,
                                 @Nullable PulsePipeMetrics metrics) {
        this.jdbc = jdbc;
        this.eventTypes = eventTypes;
        this.props = props;
        this.publisher = publisher;
        this.workSignal = workSignal;
        this.metrics = metrics;
    }

    @Transactional
    public EventDtos.EventAcceptedResponse ingest(EventDtos.EventRequest request, AuthPrincipal principal, String source) {
        Outcome outcome = ingestOne(request, principal, source);
        if (outcome.error != null) {
            if (metrics != null) metrics.recordIngestion("rejected");
            throw outcome.error;
        }
        if (metrics != null) {
            final boolean duplicate = outcome.response.duplicate();
            metrics.recordAfterCommit(() -> metrics.recordIngestion(duplicate ? "duplicate" : "accepted"));
        }
        wakeWorkersAfterCommit();
        return outcome.response;
    }

    @Transactional
    public EventDtos.BatchResponse ingestBatch(List<EventDtos.EventRequest> requests, AuthPrincipal principal, String source) {
        if (requests.size() > props.ingestion().maxBatchSize()) {
            if (metrics != null) metrics.recordIngestion("rejected");
            throw new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "BATCH_TOO_LARGE",
                    "A batch may contain at most " + props.ingestion().maxBatchSize() + " events");
        }
        List<EventDtos.BatchItemResult> results = new ArrayList<>(requests.size());
        int accepted = 0, duplicates = 0, rejected = 0;
        for (int i = 0; i < requests.size(); i++) {
            Outcome o = ingestOne(requests.get(i), principal, source);
            if (o.error != null) {
                rejected++;
                if (metrics != null) metrics.recordIngestion("rejected");
                results.add(new EventDtos.BatchItemResult(i, "REJECTED", null, false, o.error.getCode(),
                        o.error.getDetails().isEmpty() ? List.of(o.error.getMessage()) : o.error.getDetails()));
            } else if (o.response.duplicate()) {
                duplicates++;
                results.add(new EventDtos.BatchItemResult(i, "DUPLICATE", o.response.eventId(), true, null, List.of()));
            } else {
                accepted++;
                results.add(new EventDtos.BatchItemResult(i, "ACCEPTED", o.response.eventId(), false, null, List.of()));
            }
        }
        if (metrics != null && (accepted > 0 || duplicates > 0)) {
            final int committedAccepted = accepted;
            final int committedDuplicates = duplicates;
            metrics.recordAfterCommit(() -> {
                for (int i = 0; i < committedAccepted; i++) {
                    metrics.recordIngestion("accepted");
                }
                for (int i = 0; i < committedDuplicates; i++) {
                    metrics.recordIngestion("duplicate");
                }
            });
        }
        if (accepted > 0) {
            wakeWorkersAfterCommit();
        }
        return new EventDtos.BatchResponse(accepted, duplicates, rejected, results);
    }

    private Outcome ingestOne(EventDtos.EventRequest request, AuthPrincipal principal, String source) {
        if (request == null || request.eventType() == null) {
            return Outcome.error(ApiException.badRequest("VALIDATION_FAILED", "eventType is required"));
        }
        EventType type = eventTypes.find(request.eventType()).filter(EventType::isEnabled).orElse(null);
        if (type == null) {
            return Outcome.error(ApiException.unprocessable("UNSUPPORTED_EVENT_TYPE",
                    "Event type '" + request.eventType() + "' is not registered or is disabled", List.of()));
        }
        JsonNode payload = request.payload();
        if (payload == null || !payload.isObject()) {
            return Outcome.error(ApiException.badRequest("INVALID_PAYLOAD", "payload must be a JSON object"));
        }
        List<String> missing = eventTypes.requiredFields(type).stream()
                .filter(f -> !payload.hasNonNull(f)).map(f -> "payload." + f + ": is required").toList();
        if (!missing.isEmpty()) {
            return Outcome.error(ApiException.unprocessable("SCHEMA_VALIDATION_FAILED",
                    "Payload does not satisfy the schema for " + type.getCode(), missing));
        }
        String canonical = Jsons.canonical(payload);
        if (canonical.getBytes(StandardCharsets.UTF_8).length > props.ingestion().maxPayloadBytes()) {
            return Outcome.error(new ApiException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Payload exceeds " + props.ingestion().maxPayloadBytes() + " bytes"));
        }
        String hash = Hashing.sha256Hex(canonical);
        String tenant = principal.tenantId();
        int priority = request.priority() != null ? request.priority() : type.getDefaultPriority();
        UUID eventId = UUID.randomUUID();

        List<Timestamp> inserted = jdbc.query(INSERT_SQL, (rs, n) -> rs.getTimestamp(1), eventId, tenant,
                type.getCode(), Jsons.write(payload), hash, request.idempotencyKey(), type.getMaxRetries(), priority,
                type.getDestination(), source);

        if (inserted.isEmpty()) {
            // Idempotency key already used in this tenant.
            Map<String, Object> existing = jdbc.queryForMap(
                    "SELECT event_id, status, payload_hash, created_at FROM events WHERE tenant_id = ? AND idempotency_key = ?",
                    tenant, request.idempotencyKey());
            if (!hash.equals(existing.get("payload_hash"))) {
                return Outcome.error(ApiException.conflict("IDEMPOTENCY_KEY_REUSED",
                        "Idempotency key '" + request.idempotencyKey() + "' was already used with a different payload"));
            }
            return Outcome.ok(new EventDtos.EventAcceptedResponse((UUID) existing.get("event_id"),
                    (String) existing.get("status"), true, request.idempotencyKey(),
                    ((Timestamp) existing.get("created_at")).toInstant()));
        }
        Instant createdAt = inserted.get(0).toInstant();
        publisher.publishEvent(PipelineSignal.event("INGESTED", eventId, type.getCode(), type.getDestination(),
                "PENDING", "Validated and queued"));
        return Outcome.ok(new EventDtos.EventAcceptedResponse(eventId, "PENDING", false, request.idempotencyKey(), createdAt));
    }

    private void wakeWorkersAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    workSignal.notifyWork();
                }
            });
        } else {
            workSignal.notifyWork();
        }
    }

    private record Outcome(EventDtos.EventAcceptedResponse response, ApiException error) {
        static Outcome ok(EventDtos.EventAcceptedResponse r) {
            return new Outcome(r, null);
        }

        static Outcome error(ApiException e) {
            return new Outcome(null, e);
        }
    }
}
