package com.pulsepipe.entity;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

/**
 * An accepted event. State transitions performed by workers use guarded SQL updates
 * (see {@code EventStateRepository}) so that concurrent workers can never overwrite each other.
 */
@Entity
@Table(name = "events")
public class Event {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "event_id", nullable = false, unique = true)
    private UUID eventId;
    @Column(name = "tenant_id", nullable = false)
    private String tenantId;
    @Column(name = "event_type", nullable = false)
    private String eventType;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    private JsonNode payload;
    @Column(name = "payload_hash", nullable = false)
    private String payloadHash;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private EventStatus status;
    @Column(name = "idempotency_key")
    private String idempotencyKey;
    @Column(name = "retry_count", nullable = false)
    private int retryCount;
    @Column(name = "max_retries", nullable = false)
    private int maxRetries;
    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;
    @Column(name = "replay_count", nullable = false)
    private int replayCount;
    @Column(nullable = false)
    private int priority;
    @Column(nullable = false)
    private String destination;
    @Column(nullable = false)
    private String source;
    @Enumerated(EnumType.STRING)
    @Column(name = "next_attempt_type", nullable = false)
    private AttemptType nextAttemptType;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt;
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
    @Column(name = "processing_started_at")
    private Instant processingStartedAt;
    @Column(name = "processed_at")
    private Instant processedAt;
    @Column(name = "next_retry_at")
    private Instant nextRetryAt;
    @Column(name = "lease_expires_at")
    private Instant leaseExpiresAt;
    @Column(name = "locked_by")
    private String lockedBy;
    @Column(name = "last_error")
    private String lastError;
    @Enumerated(EnumType.STRING)
    @Column(name = "failure_category")
    private FailureCategory failureCategory;
    @Enumerated(EnumType.STRING)
    @Column(name = "failure_code")
    private FailureCode failureCode;
    @Column(name = "last_replayed_at")
    private Instant lastReplayedAt;
    @Column(name = "last_replayed_by")
    private String lastReplayedBy;

    protected Event() {
    }

    public Long getId() { return id; }
    public UUID getEventId() { return eventId; }
    public String getTenantId() { return tenantId; }
    public String getEventType() { return eventType; }
    public JsonNode getPayload() { return payload; }
    public String getPayloadHash() { return payloadHash; }
    public EventStatus getStatus() { return status; }
    public String getIdempotencyKey() { return idempotencyKey; }
    public int getRetryCount() { return retryCount; }
    public int getMaxRetries() { return maxRetries; }
    public int getAttemptCount() { return attemptCount; }
    public int getReplayCount() { return replayCount; }
    public int getPriority() { return priority; }
    public String getDestination() { return destination; }
    public String getSource() { return source; }
    public AttemptType getNextAttemptType() { return nextAttemptType; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public Instant getProcessingStartedAt() { return processingStartedAt; }
    public Instant getProcessedAt() { return processedAt; }
    public Instant getNextRetryAt() { return nextRetryAt; }
    public Instant getLeaseExpiresAt() { return leaseExpiresAt; }
    public String getLockedBy() { return lockedBy; }
    public String getLastError() { return lastError; }
    public FailureCategory getFailureCategory() { return failureCategory; }
    public FailureCode getFailureCode() { return failureCode; }
    public Instant getLastReplayedAt() { return lastReplayedAt; }
    public String getLastReplayedBy() { return lastReplayedBy; }
}
