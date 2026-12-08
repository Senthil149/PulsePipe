package com.pulsepipe.analytics;

import com.pulsepipe.dto.OpsDtos;
import com.pulsepipe.worker.WorkerRegistry;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class AnalyticsDtos {
    private AnalyticsDtos() {
    }

    /**
     * Definitions (all computed from database rows):
     * successRate = PROCESSED / (PROCESSED + DEAD_LETTER + FAILED + QUARANTINED) over all events;
     * recoverySuccessRate = share of events that failed at least once and later reached PROCESSED,
     * among such events that reached a terminal state;
     * eventsPerMinute = events processed in the last 5 minutes / 5.
     */
    public record Overview(Instant generatedAt, long total, Map<String, Long> byStatus, long processed, long failed,
                           long pending, long processing, long retryScheduled, long deadLetter, long quarantined,
                           Double successRate, Double recoverySuccessRate, Double avgLatencyMs, Double p95LatencyMs,
                           long retriesLastHour, long attemptsLastHour, double eventsPerMinute, long openIncidents,
                           long pendingApprovals, List<WorkerRegistry.WorkerSnapshot> workers,
                           List<OpsDtos.CircuitDto> circuits) {
    }

    public record TimeBucket(Instant bucket, long ingested, long processed, long failedAttempts, long retries) {
    }

    public record BreakdownRow(String key, long total, long processed, long failed, long deadLetter, long quarantined,
                               long pending, Double avgLatencyMs) {
    }

    public record CodeCount(String code, String category, long count) {
    }

    public record AttemptStats(String attemptType, long total, long success, long failure) {
    }

    public record Breakdown(int hours, List<BreakdownRow> byEventType, List<BreakdownRow> byDestination,
                            List<CodeCount> failureCodes, List<AttemptStats> attemptsByType,
                            Map<String, Double> latencyPercentilesMs) {
    }
}
