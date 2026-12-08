package com.pulsepipe.recovery;

import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.audit.AuditService;
import com.pulsepipe.dto.Mappers;
import com.pulsepipe.dto.OpsDtos;
import com.pulsepipe.dto.PageResponse;
import com.pulsepipe.entity.FailureCategory;
import com.pulsepipe.entity.Incident;
import com.pulsepipe.entity.IncidentStatus;
import com.pulsepipe.entity.Severity;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.intelligence.ErrorNormalizer;
import com.pulsepipe.repository.IncidentRepository;
import com.pulsepipe.security.CurrentActor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Groups failures into incidents by fingerprint. Deduplication is enforced by a partial unique index
 * (one non-resolved incident per fingerprint) and an atomic upsert, so concurrent workers reporting
 * the same problem increment one incident instead of creating many.
 */
@Service
public class IncidentService {
    private static final String UPSERT = """
            INSERT INTO incidents (fingerprint, title, status, severity, destination, event_type, failure_code, summary)
            VALUES (?, ?, 'OPEN', ?, ?, ?, ?, ?)
            ON CONFLICT (fingerprint) WHERE status <> 'RESOLVED'
            DO UPDATE SET occurrences = incidents.occurrences + 1,
                          last_seen_at = now(),
                          severity = CASE
                              WHEN incidents.severity = 'CRITICAL' OR incidents.occurrences + 1 >= 50 THEN 'CRITICAL'
                              WHEN incidents.severity = 'HIGH' OR incidents.occurrences + 1 >= 10 THEN 'HIGH'
                              ELSE incidents.severity END
            RETURNING id, (xmax = 0) AS created
            """;

    private final JdbcTemplate jdbc;
    private final IncidentRepository repository;
    private final AuditService audit;
    private final ApplicationEventPublisher publisher;

    public IncidentService(JdbcTemplate jdbc, IncidentRepository repository, AuditService audit,
                           ApplicationEventPublisher publisher) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.audit = audit;
        this.publisher = publisher;
    }

    /** Records an event-level failure (dead letter, failed, quarantined) against an incident. */
    @Transactional
    public long recordEventFailure(String destination, String eventType, Classification c, String terminalStatus) {
        boolean permanent = c.category() == FailureCategory.PERMANENT;
        String fingerprint = permanent
                ? ErrorNormalizer.fingerprint("event", eventType, c.code().name(), ErrorNormalizer.normalize(c.errorMessage()))
                : ErrorNormalizer.fingerprint("event", destination, c.code().name());
        String title = permanent
                ? eventType + " events rejected: " + c.code()
                : "Events to " + destination + " reaching " + terminalStatus + " (" + c.code() + ")";
        Severity severity = permanent ? Severity.LOW : Severity.MEDIUM;
        String summary = (permanent
                ? "Events of type " + eventType + " fail permanently with " + c.code() + ". They are quarantined and will not be retried automatically."
                : "Events for " + destination + " exhausted their retry budget with " + c.code() + " and were moved to " + terminalStatus + ".")
                + " First error: " + c.errorMessage();
        return upsert(fingerprint, title, severity, destination, eventType, c.code().name(), summary);
    }

    @Transactional
    public long recordCircuitOpened(String destination, String reason) {
        return upsert(circuitFingerprint(destination), "Destination " + destination + " unavailable – circuit open",
                Severity.HIGH, destination, null, "SERVICE_UNAVAILABLE",
                "The circuit breaker for " + destination + " opened: " + reason + ". Delivery to it is paused; queued events are kept.");
    }

    /** Auto-resolves the circuit incident when the destination recovers. Returns the incident id if one was resolved. */
    @Transactional
    public Long resolveCircuitIncident(String destination) {
        return repository.findFirstByFingerprintAndStatusNot(circuitFingerprint(destination), IncidentStatus.RESOLVED)
                .map(i -> {
                    i.resolve("Auto-resolved: circuit closed after successful half-open probes (DESTINATION_RECOVERED).");
                    audit.record("system:circuit-breaker", "INCIDENT_AUTO_RESOLVED", "Incident", i.getId(), Map.of("destination", destination));
                    publisher.publishEvent(PipelineSignal.system("INCIDENT", destination, "Incident resolved: " + i.getTitle(),
                            Map.of("incidentId", i.getId(), "status", "RESOLVED")));
                    return i.getId();
                }).orElse(null);
    }

    private long upsert(String fingerprint, String title, Severity severity, String destination, String eventType,
                        String failureCode, String summary) {
        Map<String, Object> row = jdbc.queryForMap(UPSERT, fingerprint, title, severity.name(), destination, eventType,
                failureCode, summary);
        long id = ((Number) row.get("id")).longValue();
        if (Boolean.TRUE.equals(row.get("created"))) {
            audit.record("system:incident-manager", "INCIDENT_OPENED", "Incident", id, Map.of("title", title));
            publisher.publishEvent(PipelineSignal.system("INCIDENT", destination, "Incident opened: " + title,
                    Map.of("incidentId", id, "status", "OPEN", "severity", severity.name())));
        }
        return id;
    }

    private static String circuitFingerprint(String destination) {
        return ErrorNormalizer.fingerprint("circuit", destination);
    }

    @Transactional(readOnly = true)
    public PageResponse<OpsDtos.IncidentDto> list(String status, int page, int size) {
        Set<IncidentStatus> statuses = status == null || status.isBlank() || "ALL".equalsIgnoreCase(status)
                ? EnumSet.allOf(IncidentStatus.class)
                : "ACTIVE".equalsIgnoreCase(status) ? EnumSet.of(IncidentStatus.OPEN, IncidentStatus.ACKNOWLEDGED)
                : EnumSet.of(IncidentStatus.valueOf(status.toUpperCase()));
        return PageResponse.of(repository.findByStatusInOrderByLastSeenAtDesc(statuses, PageRequest.of(page, size)), Mappers::incident);
    }

    @Transactional(readOnly = true)
    public Incident get(long id) {
        return repository.findById(id).orElseThrow(() -> ApiException.notFound("Incident"));
    }

    @Transactional
    public OpsDtos.IncidentDto acknowledge(long id) {
        Incident i = get(id);
        if (i.getStatus() != IncidentStatus.OPEN) {
            throw ApiException.conflict("INVALID_STATE", "Only OPEN incidents can be acknowledged");
        }
        i.acknowledge(CurrentActor.name());
        audit.record(CurrentActor.name(), "INCIDENT_ACKNOWLEDGED", "Incident", id, Map.of());
        return Mappers.incident(i);
    }

    @Transactional
    public OpsDtos.IncidentDto resolve(long id, String note) {
        Incident i = get(id);
        if (i.getStatus() == IncidentStatus.RESOLVED) {
            throw ApiException.conflict("INVALID_STATE", "Incident is already resolved");
        }
        i.resolve(note == null || note.isBlank() ? "Resolved by " + CurrentActor.name() : note);
        audit.record(CurrentActor.name(), "INCIDENT_RESOLVED", "Incident", id, Map.of("note", i.getResolutionNote()));
        return Mappers.incident(i);
    }

    public List<OpsDtos.IncidentDto> active(int limit) {
        return list("ACTIVE", 0, limit).items();
    }
}
