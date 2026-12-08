package com.pulsepipe.controller;

import com.pulsepipe.dto.EventDtos;
import com.pulsepipe.dto.PageResponse;
import com.pulsepipe.dto.RecoveryDtos;
import com.pulsepipe.security.AuthPrincipal;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.service.EventIngestionService;
import com.pulsepipe.service.EventQueryService;
import com.pulsepipe.service.ReplayService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.UUID;

@RestController
@RequestMapping("/api/v1/events")
@Tag(name = "Events", description = "Ingestion and inspection of events")
public class EventController {
    private final EventIngestionService ingestion;
    private final EventQueryService query;
    private final ReplayService replay;

    public EventController(EventIngestionService ingestion, EventQueryService query, ReplayService replay) {
        this.ingestion = ingestion;
        this.query = query;
        this.replay = replay;
    }

    @PostMapping
    @Operation(summary = "Submit one event",
            description = "Returns 202 once the event is durably stored. Re-submitting with the same idempotency key "
                    + "(body field or Idempotency-Key header) returns 200 with the original event id and duplicate=true; "
                    + "the same key with a different payload returns 409.")
    @ApiResponse(responseCode = "202", description = "Accepted and stored")
    @ApiResponse(responseCode = "200", description = "Duplicate of an earlier submission")
    @ApiResponse(responseCode = "409", description = "Idempotency key reused with a different payload")
    @ApiResponse(responseCode = "422", description = "Unknown event type or schema validation failed")
    public ResponseEntity<EventDtos.EventAcceptedResponse> submit(
            @Valid @RequestBody EventDtos.EventRequest request,
            @Parameter(description = "Alternative to the idempotencyKey body field")
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyHeader) {
        EventDtos.EventRequest effective = request.idempotencyKey() == null && idempotencyHeader != null
                ? new EventDtos.EventRequest(request.eventType(), request.payload(), idempotencyHeader, request.priority())
                : request;
        if (effective.idempotencyKey() != null && !effective.idempotencyKey().matches("^[A-Za-z0-9._:\\-]{1,128}$")) {
            throw com.pulsepipe.exception.ApiException.badRequest("VALIDATION_FAILED", "Idempotency-Key has invalid characters");
        }
        AuthPrincipal p = CurrentActor.principal().orElseThrow();
        EventDtos.EventAcceptedResponse r = ingestion.ingest(effective, p, p.isApiKey() ? "API" : "DASHBOARD");
        return ResponseEntity.status(r.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED).body(r);
    }

    @PostMapping("/batch")
    @Operation(summary = "Submit up to 500 events", description = "Each item is validated independently; valid items are stored even if others are rejected.")
    public ResponseEntity<EventDtos.BatchResponse> submitBatch(@Valid @RequestBody EventDtos.BatchEventRequest request) {
        AuthPrincipal p = CurrentActor.principal().orElseThrow();
        EventDtos.BatchResponse r = ingestion.ingestBatch(request.events(), p, p.isApiKey() ? "API" : "DASHBOARD");
        return ResponseEntity.status(r.accepted() > 0 ? HttpStatus.ACCEPTED : HttpStatus.OK).body(r);
    }

    @GetMapping
    @Operation(summary = "List events (paginated, newest first)", description = "API keys only see their own tenant's events.")
    public PageResponse<EventDtos.EventSummary> list(
            @RequestParam(required = false) @Parameter(description = "Comma-separated statuses") String status,
            @RequestParam(required = false) String eventType,
            @RequestParam(required = false) String destination,
            @RequestParam(required = false) String failureCode,
            @RequestParam(required = false) @Parameter(description = "Event id, idempotency key or error text") String search,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) Instant to,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return query.list(new EventQueryService.Filter(status, eventType, destination, failureCode, search, from, to),
                page, size, CurrentActor.principal().orElseThrow());
    }

    @GetMapping("/{eventId}")
    @Operation(summary = "Event details with payload, attempt history and recovery actions")
    public EventDtos.EventDetail get(@PathVariable UUID eventId) {
        return query.get(eventId, CurrentActor.principal().orElseThrow());
    }

    @PostMapping("/{eventId}/retry")
    @PreAuthorize("hasRole('OPERATOR')")
    @Operation(summary = "Manually retry one event now (DEAD_LETTER, FAILED, QUARANTINED or RETRY_SCHEDULED)")
    public RecoveryDtos.OperationResult retry(@PathVariable UUID eventId, @RequestBody(required = false) RecoveryDtos.ReplayRequest body) {
        return replay.retryOne(eventId, body == null ? null : body.reason(), false);
    }
}
