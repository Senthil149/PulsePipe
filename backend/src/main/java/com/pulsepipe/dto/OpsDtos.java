package com.pulsepipe.dto;

import jakarta.validation.constraints.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class OpsDtos {
    private OpsDtos() {
    }

    public record CircuitDto(String destination, String state, int consecutiveFailures, int halfOpenSuccesses,
                             int halfOpenInFlight, Instant openedAt, Instant lastFailureAt, Instant lastTransitionAt,
                             String lastTransitionReason, int openCount, Instant retryAt, int failureThreshold,
                             long openDurationSeconds, long waitingEvents,
                             int windowSize, int minimumCalls, int failureRateThresholdPercent,
                             int windowCalls, int windowFailures, double failureRatePercent) {
    }

    public record IncidentDto(Long id, String title, String status, String severity, String destination,
                              String eventType, String failureCode, String summary, int occurrences,
                              Instant firstSeenAt, Instant lastSeenAt, String acknowledgedBy, Instant resolvedAt,
                              String resolutionNote) {
    }

    public record ResolveRequest(@Size(max = 500) String note) {
    }

    public record AuditDto(Long id, String actor, String action, String entityType, String entityId,
                           Object details, Instant createdAt) {
    }

    public record ApiKeyDto(Long id, String name, String keyPrefix, String tenantId, String createdBy,
                            Instant createdAt, Instant lastUsedAt, Instant revokedAt) {
    }

    public record CreateApiKeyRequest(@NotBlank @Size(max = 100) String name,
                                      @NotBlank @Size(max = 64) @Pattern(regexp = "^[a-z0-9][a-z0-9-]*$") String tenantId) {
    }

    public record CreatedApiKey(ApiKeyDto key, String plaintextKey, String warning) {
    }

    public record EventTypeDto(String code, String description, String destination, List<String> requiredFields,
                               int maxRetries, int defaultPriority, boolean enabled) {
    }

    public record FailureInjectionRequest(
            @NotBlank String mode,
            @Min(0) @Max(100) Integer failureRatePercent,
            @Min(1) @Max(3600) Integer durationSeconds,
            @Min(1) @Max(100000) Integer maxFailures) {
    }

    public record FailureInjectionDto(String destination, String mode, int failureRatePercent, Instant expiresAt,
                                      Integer remainingFailures, long injectedFailures) {
    }

    public record GenerateRequest(@Min(1) @Max(2000) int count, List<String> eventTypes,
                                  @Min(0) @Max(100) Integer invalidPercent) {
    }

    public record TrafficRequest(boolean enabled, @Min(1) @Max(200) Integer eventsPerSecond) {
    }

    public record SimulatorStatus(boolean enabled, boolean trafficEnabled, int trafficEventsPerSecond,
                                  List<FailureInjectionDto> injections, List<String> destinations,
                                  Map<String, Long> deliveredByDestination, String notice) {
    }

    public record SettingsDto(Map<String, Object> worker, Map<String, Object> retry, Map<String, Object> circuit,
                              Map<String, Object> approval, Map<String, Object> ingestion,
                              Map<String, Object> simulator) {
    }
}
