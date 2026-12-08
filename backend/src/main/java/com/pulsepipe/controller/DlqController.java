package com.pulsepipe.controller;

import com.pulsepipe.dto.EventDtos;
import com.pulsepipe.dto.PageResponse;
import com.pulsepipe.dto.RecoveryDtos;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.service.EventQueryService;
import com.pulsepipe.service.ReplayService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/dlq")
@Tag(name = "Dead Letter Queue")
public class DlqController {
    private final EventQueryService query;
    private final ReplayService replay;

    public DlqController(EventQueryService query, ReplayService replay) {
        this.query = query;
        this.replay = replay;
    }

    @GetMapping
    @Operation(summary = "List dead-lettered, failed and quarantined events")
    public PageResponse<EventDtos.EventSummary> list(@RequestParam(defaultValue = "DEAD_LETTER,FAILED,QUARANTINED") String status,
                                                     @RequestParam(required = false) String eventType,
                                                     @RequestParam(required = false) String destination,
                                                     @RequestParam(required = false) String failureCode,
                                                     @RequestParam(required = false) String search,
                                                     @RequestParam(defaultValue = "0") int page,
                                                     @RequestParam(defaultValue = "25") int size) {
        return query.list(new EventQueryService.Filter(status, eventType, destination, failureCode, search, null, null),
                page, size, CurrentActor.principal().orElseThrow());
    }

    @PostMapping("/{eventId}/replay")
    @PreAuthorize("hasRole('OPERATOR')")
    @Operation(summary = "Replay a single event (keeps its id and history; fresh retry budget)")
    public RecoveryDtos.OperationResult replay(@PathVariable UUID eventId, @RequestBody(required = false) RecoveryDtos.ReplayRequest body) {
        return replay.retryOne(eventId, body == null ? null : body.reason(), true);
    }

    @PostMapping("/bulk-replay")
    @PreAuthorize("hasRole('OPERATOR')")
    @ResponseStatus(HttpStatus.ACCEPTED)
    @Operation(summary = "Request a bulk replay", description = "Never executes immediately: creates an approval request that an ADMIN must approve.")
    public RecoveryDtos.OperationResult bulkReplay(@Valid @RequestBody RecoveryDtos.BulkReplayRequest request) {
        return replay.requestBulkReplay(request);
    }
}
