package com.pulsepipe.dto;

import com.fasterxml.jackson.databind.JsonNode;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class EventDtos {
    private EventDtos() {
    }

    @Schema(example = """
            {"eventType":"ORDER_CREATED","idempotencyKey":"order-10045-created",
             "payload":{"orderId":"10045","customerId":"c-77","items":[{"sku":"SKU-1","qty":2}],"totalAmount":59.90}}""")
    public record EventRequest(
            @NotBlank @Size(max = 64) @Pattern(regexp = "^[A-Z][A-Z0-9_]*$", message = "must be UPPER_SNAKE_CASE")
            String eventType,
            @NotNull JsonNode payload,
            @Size(max = 128) @Pattern(regexp = "^[A-Za-z0-9._:\\-]+$", message = "may contain letters, digits and . _ : -")
            String idempotencyKey,
            @Min(0) @Max(9) Integer priority) {
    }

    public record BatchEventRequest(@NotEmpty @Valid List<EventRequest> events) {
    }

    @Schema(description = "Result of submitting one event")
    public record EventAcceptedResponse(UUID eventId, String status, boolean duplicate, String idempotencyKey,
                                        Instant acceptedAt) {
    }

    public record BatchItemResult(int index, String outcome, UUID eventId, boolean duplicate, String errorCode,
                                  List<String> errors) {
    }

    public record BatchResponse(int accepted, int duplicates, int rejected, List<BatchItemResult> results) {
    }

    public record EventSummary(UUID eventId, String tenantId, String eventType, String status, String destination,
                               int priority, int retryCount, int maxRetries, int attemptCount, int replayCount,
                               String failureCategory, String failureCode, String lastError, String source,
                               Instant createdAt, Instant updatedAt, Instant processedAt, Instant nextRetryAt,
                               Instant lastReplayedAt, String lastReplayedBy) {
    }

    public record AttemptDto(int attemptNumber, String attemptType, String workerId, Instant startedAt,
                             Instant finishedAt, Long durationMs, String outcome, String failureCategory,
                             String failureCode, String errorMessage, String classificationReason,
                             String recoveryDecision) {
    }

    public record EventDetail(EventSummary event, JsonNode payload, String idempotencyKey, String payloadHash,
                              Instant processingStartedAt, String lockedBy, Instant leaseExpiresAt,
                              List<AttemptDto> attempts, List<RecoveryDtos.RecoveryActionDto> recoveryActions) {
    }
}
