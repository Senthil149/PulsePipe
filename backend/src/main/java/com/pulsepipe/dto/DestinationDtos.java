package com.pulsepipe.dto;

import com.pulsepipe.entity.DestinationMode;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.Map;

/**
 * Sanitized DTOs for destination configuration and webhook lifecycle management.
 * Encrypted secrets and plaintext signing keys are never exposed in {@link DestinationDto}.
 */
public final class DestinationDtos {
    private DestinationDtos() {
    }

    public record DestinationDto(
            String code,
            String name,
            DestinationMode mode,
            String endpointUrl,
            int timeoutMs,
            Map<String, String> customHeaders,
            boolean enabled,
            boolean hasSecret,
            String secretPrefix,
            boolean hasPreviousSecret,
            Instant previousSecretExpiresAt,
            Instant createdAt,
            Instant updatedAt,
            String updatedBy) {
    }

    /**
     * Request to register a new destination.
     * Note: {@code customHeaders} must contain non-secret metadata only; credential-bearing,
     * transport, and {@code X-PulsePipe-*} headers are rejected.
     */
    public record CreateDestinationRequest(
            @NotBlank @Pattern(regexp = "^[a-z0-9][a-z0-9_-]{1,62}$",
                    message = "code must be 2-63 lowercase alphanumeric characters, '-' or '_'") String code,
            @NotBlank @Size(max = 100) String name,
            @NotNull DestinationMode mode,
            @Size(max = 2048) String endpointUrl,
            @Min(500) @Max(15000) Integer timeoutMs,
            Map<String, String> customHeaders,
            Boolean enabled) {
    }

    /**
     * Request to update an existing destination's configuration.
     * Note: {@code customHeaders} must contain non-secret metadata only; credential-bearing,
     * transport, and {@code X-PulsePipe-*} headers are rejected.
     */
    public record UpdateDestinationRequest(
            @NotBlank @Size(max = 100) String name,
            @NotNull DestinationMode mode,
            @Size(max = 2048) String endpointUrl,
            @Min(500) @Max(15000) Integer timeoutMs,
            Map<String, String> customHeaders,
            @NotNull Boolean enabled) {
    }

    /** Returned when a destination is created or first receives a generated signing secret. */
    public record DestinationSecretResponse(
            DestinationDto destination,
            String signingSecret,
            String warning) {
    }

    /** Returned once on secret rotation with the new plaintext secret and grace-period expiry. */
    public record RotateSecretResponse(
            DestinationDto destination,
            String signingSecret,
            Instant previousSecretExpiresAt,
            String warning) {
    }

    /** Result of a signed {@code PULSEPIPE_TEST} delivery check. */
    public record WebhookTestResponse(
            String destination,
            boolean reachable,
            Integer statusCode,
            long durationMs,
            String detail) {
    }
}
