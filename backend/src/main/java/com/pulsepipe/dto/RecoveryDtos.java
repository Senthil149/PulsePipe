package com.pulsepipe.dto;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class RecoveryDtos {
    private RecoveryDtos() {
    }

    public record RecoveryActionDto(Long id, String playbookCode, String actionType, String mode, String status,
                                    String scopeKey, String destination, JsonNode parameters, String reason,
                                    String result, int affectedCount, String triggeredBy, Instant createdAt,
                                    Instant executedAt, Long incidentId) {
    }

    public record PlaybookDto(String code, String name, String description, String triggerCondition,
                              String failureCategory, String eligibilityRule, String action, String mode,
                              int maxExecutions, int executionWindowSeconds, int cooldownSeconds,
                              String permissionLevel, boolean enabled, Instant updatedAt,
                              long executionsInWindow) {
    }

    public record PlaybookChangeRequest(Boolean enabled, @Min(1) @Max(1_000_000) Integer maxExecutions,
                                        @Min(0) @Max(86_400) Integer cooldownSeconds,
                                        @Min(60) @Max(604_800) Integer executionWindowSeconds,
                                        @NotBlank @Size(max = 500) String reason) {
    }

    public record ReplayRequest(@Size(max = 500) String reason) {
    }

    public record BulkReplayRequest(List<UUID> eventIds, String status, String eventType, String destination,
                                    String failureCode, @NotBlank @Size(max = 500) String reason) {
    }

    public record ApprovalDto(Long id, String requestedBy, Instant requestedAt, Instant expiresAt, String decision,
                              String decidedBy, Instant decidedAt, String comment, RecoveryActionDto action) {
    }

    public record DecisionRequest(@Size(max = 500) String comment) {
    }

    public record OperationResult(String message, Long recoveryActionId, Long approvalId, int affectedCount) {
    }
}
