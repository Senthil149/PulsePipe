package com.pulsepipe.controller;

import com.pulsepipe.analytics.AnalyticsDtos;
import com.pulsepipe.analytics.AnalyticsService;
import com.pulsepipe.analytics.LiveEventBroadcaster;
import com.pulsepipe.circuitbreaker.CircuitBreakerService;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.dto.*;
import com.pulsepipe.intelligence.PulsePilotDtos;
import com.pulsepipe.intelligence.PulsePilotService;
import com.pulsepipe.recovery.IncidentService;
import com.pulsepipe.repository.AuditLogRepository;
import com.pulsepipe.repository.EventAttemptRepository;
import com.pulsepipe.repository.EventRepository;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.service.EventTypeService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-mostly operational endpoints: analytics, live stream, circuits, incidents, PulsePilot, audit, settings. */
@RestController
@RequestMapping("/api/v1")
public class OperationsController {
    private final AnalyticsService analytics;
    private final LiveEventBroadcaster broadcaster;
    private final CircuitBreakerService circuit;
    private final IncidentService incidents;
    private final PulsePilotService pilot;
    private final AuditLogRepository audit;
    private final EventAttemptRepository attempts;
    private final EventRepository events;
    private final EventTypeService eventTypes;
    private final PulsePipeProperties props;

    public OperationsController(AnalyticsService analytics, LiveEventBroadcaster broadcaster, CircuitBreakerService circuit,
                                IncidentService incidents, PulsePilotService pilot, AuditLogRepository audit,
                                EventAttemptRepository attempts, EventRepository events, EventTypeService eventTypes,
                                PulsePipeProperties props) {
        this.analytics = analytics;
        this.broadcaster = broadcaster;
        this.circuit = circuit;
        this.incidents = incidents;
        this.pilot = pilot;
        this.audit = audit;
        this.attempts = attempts;
        this.events = events;
        this.eventTypes = eventTypes;
        this.props = props;
    }

    @Tag(name = "Analytics")
    @GetMapping("/analytics/overview")
    @Operation(summary = "Headline metrics computed from database rows")
    public AnalyticsDtos.Overview overview() {
        return analytics.overview();
    }

    @Tag(name = "Analytics")
    @GetMapping("/analytics/throughput")
    public List<AnalyticsDtos.TimeBucket> throughput(@RequestParam(defaultValue = "60") int minutes,
                                                     @RequestParam(defaultValue = "60") int bucketSeconds) {
        return analytics.throughput(minutes, bucketSeconds);
    }

    @Tag(name = "Analytics")
    @GetMapping("/analytics/breakdown")
    public AnalyticsDtos.Breakdown breakdown(@RequestParam(defaultValue = "24") int hours) {
        return analytics.breakdown(hours);
    }

    @Tag(name = "Analytics")
    @GetMapping("/attempts")
    @Operation(summary = "Most recent processing attempts across all events")
    @Transactional(readOnly = true)
    public List<Map<String, Object>> recentAttempts(@RequestParam(defaultValue = "50") int limit) {
        var page = attempts.findAllByOrderByIdDesc(PageRequest.of(0, Math.min(Math.max(limit, 1), 200)));
        Map<Long, com.pulsepipe.entity.Event> byId = new java.util.HashMap<>();
        events.findAllById(page.getContent().stream().map(a -> a.getEventDbId()).distinct().toList())
                .forEach(e -> byId.put(e.getId(), e));
        return page.getContent().stream().map(a -> {
            Map<String, Object> m = new LinkedHashMap<>();
            var e = byId.get(a.getEventDbId());
            m.put("eventId", e == null ? null : e.getEventId());
            m.put("eventType", e == null ? null : e.getEventType());
            m.put("destination", e == null ? null : e.getDestination());
            m.put("attempt", Mappers.attempt(a));
            return m;
        }).toList();
    }

    @Tag(name = "Live")
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(summary = "Server-Sent Events: 'pipeline' (real state changes), 'metrics' (every 2s), 'heartbeat'")
    public SseEmitter stream() {
        return broadcaster.subscribe();
    }

    @Tag(name = "Circuit breakers")
    @GetMapping("/circuits")
    public List<OpsDtos.CircuitDto> circuits() {
        return analytics.circuitStates();
    }

    @Tag(name = "Circuit breakers")
    @PostMapping("/circuits/{destination}/close")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Force a circuit closed (ADMIN override; audited)")
    public List<OpsDtos.CircuitDto> forceClose(@PathVariable String destination) {
        circuit.forceClose(destination, CurrentActor.name());
        return analytics.circuitStates();
    }

    @Tag(name = "Incidents")
    @GetMapping("/incidents")
    public PageResponse<OpsDtos.IncidentDto> incidents(@RequestParam(defaultValue = "ACTIVE") String status,
                                                       @RequestParam(defaultValue = "0") int page,
                                                       @RequestParam(defaultValue = "25") int size) {
        return incidents.list(status, page, Math.min(size, 100));
    }

    @Tag(name = "Incidents")
    @GetMapping("/incidents/{id}")
    public OpsDtos.IncidentDto incident(@PathVariable long id) {
        return Mappers.incident(incidents.get(id));
    }

    @Tag(name = "Incidents")
    @PostMapping("/incidents/{id}/acknowledge")
    @PreAuthorize("hasRole('OPERATOR')")
    public OpsDtos.IncidentDto acknowledge(@PathVariable long id) {
        return incidents.acknowledge(id);
    }

    @Tag(name = "Incidents")
    @PostMapping("/incidents/{id}/resolve")
    @PreAuthorize("hasRole('OPERATOR')")
    public OpsDtos.IncidentDto resolve(@PathVariable long id, @Valid @RequestBody(required = false) OpsDtos.ResolveRequest body) {
        return incidents.resolve(id, body == null ? null : body.note());
    }

    @Tag(name = "PulsePilot")
    @GetMapping("/pulsepilot/analysis")
    @Operation(summary = "Evidence-based failure analysis: facts, suspected causes, recommendations")
    public PulsePilotDtos.Analysis analysis(@RequestParam(defaultValue = "60") int windowMinutes) {
        return pilot.analyze(windowMinutes);
    }

    @Tag(name = "PulsePilot")
    @GetMapping("/pulsepilot/incidents/{id}")
    public PulsePilotDtos.IncidentBriefing briefing(@PathVariable long id) {
        return pilot.briefing(id);
    }

    @Tag(name = "Audit")
    @GetMapping("/audit")
    @PreAuthorize("hasRole('OPERATOR')")
    @Transactional(readOnly = true)
    public PageResponse<OpsDtos.AuditDto> audit(@RequestParam(required = false) String entityType,
                                                @RequestParam(required = false) String entityId,
                                                @RequestParam(defaultValue = "0") int page,
                                                @RequestParam(defaultValue = "50") int size) {
        var pr = PageRequest.of(page, Math.min(size, 200));
        return entityType != null && entityId != null
                ? PageResponse.of(audit.findByEntityTypeAndEntityIdOrderByCreatedAtDesc(entityType, entityId, pr), Mappers::audit)
                : PageResponse.of(audit.findAllByOrderByCreatedAtDesc(pr), Mappers::audit);
    }

    @Tag(name = "Settings")
    @GetMapping("/event-types")
    public List<OpsDtos.EventTypeDto> eventTypes() {
        return eventTypes.list();
    }

    @Tag(name = "Settings")
    @GetMapping("/settings")
    @Operation(summary = "Effective runtime configuration (no secrets)")
    public OpsDtos.SettingsDto settings() {
        var w = props.worker();
        var r = props.retry();
        var c = props.circuit();
        var a = props.approval();
        var i = props.ingestion();
        var s = props.simulator();
        return new OpsDtos.SettingsDto(
                Map.of("enabled", w.enabled(), "count", w.count(), "batchSize", w.batchSize(), "pollIntervalMs", w.pollIntervalMs(),
                        "leaseSeconds", w.leaseSeconds(), "deliveryTimeoutMs", w.deliveryTimeoutMs()),
                Map.of("baseDelayMs", r.baseDelayMs(), "maxDelayMs", r.maxDelayMs(), "multiplier", r.multiplier(),
                        "jitter", r.jitter(), "unknownMaxRetries", r.unknownMaxRetries()),
                Map.ofEntries(
                        Map.entry("failureThreshold", c.failureThreshold()),
                        Map.entry("slidingWindowSize", c.slidingWindowSize()),
                        Map.entry("minimumCalls", c.minimumCalls()),
                        Map.entry("failureRateThresholdPercent", c.failureRateThresholdPercent()),
                        Map.entry("openDurationSeconds", c.openDurationSeconds()),
                        Map.entry("halfOpenMaxCalls", c.halfOpenMaxCalls()),
                        Map.entry("halfOpenSuccessThreshold", c.halfOpenSuccessThreshold()),
                        Map.entry("resumeRatePerSecond", c.resumeRatePerSecond())),
                Map.of("ttlMinutes", a.ttlMinutes(), "requireDistinctApprover", a.requireDistinctApprover(),
                        "maxBulkReplaySize", a.maxBulkReplaySize()),
                Map.of("maxBatchSize", i.maxBatchSize(), "maxPayloadBytes", i.maxPayloadBytes(), "maxRequestBytes", i.maxRequestBytes()),
                Map.of("enabled", s.enabled(), "baseLatencyMs", s.baseLatencyMs(), "latencyJitterMs", s.latencyJitterMs()));
    }
}
