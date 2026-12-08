package com.pulsepipe.worker;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.entity.AttemptType;
import com.pulsepipe.recovery.ClaimedEventView;

import java.util.UUID;

/** Snapshot of an event taken when a worker claims it. {@code attemptNumber} is unique per event. */
public record ClaimedEvent(long id, UUID eventId, String tenantId, String eventType, String destination,
                           JsonNode payload, int retryCount, int maxRetries, int attemptNumber,
                           AttemptType attemptType, int replayCount) implements ClaimedEventView {
}
