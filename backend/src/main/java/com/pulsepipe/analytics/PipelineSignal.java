package com.pulsepipe.analytics;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

/**
 * A real state change in the pipeline, published after the database transaction that caused it
 * commits. The dashboard's live pipeline animates only these signals.
 *
 * @param stage INGESTED, PROCESSING, PROCESSED, RECOVERED, FAILED, RETRY_SCHEDULED, DEAD_LETTER,
 *              QUARANTINED, REPLAY_QUEUED, CIRCUIT, INCIDENT, APPROVAL, RECOVERY_ACTION
 */
public record PipelineSignal(String stage, UUID eventId, String eventType, String destination, String status,
                             String detail, Instant at, Map<String, Object> data) {

    public static PipelineSignal event(String stage, UUID eventId, String eventType, String destination,
                                       String status, String detail) {
        return new PipelineSignal(stage, eventId, eventType, destination, status, detail, Instant.now(), Map.of());
    }

    public static PipelineSignal system(String stage, String destination, String detail, Map<String, Object> data) {
        return new PipelineSignal(stage, null, null, destination, null, detail, Instant.now(), data);
    }
}
