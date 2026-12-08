package com.pulsepipe.entity;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "event_attempts")
public class EventAttempt {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "event_id", nullable = false)
    private Long eventDbId;
    @Column(name = "attempt_number", nullable = false)
    private int attemptNumber;
    @Enumerated(EnumType.STRING)
    @Column(name = "attempt_type", nullable = false)
    private AttemptType attemptType;
    @Column(name = "worker_id", nullable = false)
    private String workerId;
    @Column(name = "started_at", nullable = false)
    private Instant startedAt;
    @Column(name = "finished_at")
    private Instant finishedAt;
    @Column(name = "duration_ms")
    private Long durationMs;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private AttemptOutcome outcome;
    @Enumerated(EnumType.STRING)
    @Column(name = "failure_category")
    private FailureCategory failureCategory;
    @Enumerated(EnumType.STRING)
    @Column(name = "failure_code")
    private FailureCode failureCode;
    @Column(name = "error_message")
    private String errorMessage;
    @Column(name = "classification_reason")
    private String classificationReason;
    @Column(name = "recovery_decision")
    private String recoveryDecision;

    protected EventAttempt() {
    }

    public EventAttempt(Long eventDbId, int attemptNumber, AttemptType attemptType, String workerId,
                        Instant startedAt, Instant finishedAt, AttemptOutcome outcome) {
        this.eventDbId = eventDbId;
        this.attemptNumber = attemptNumber;
        this.attemptType = attemptType;
        this.workerId = workerId;
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
        this.durationMs = finishedAt == null ? null : Math.max(0, finishedAt.toEpochMilli() - startedAt.toEpochMilli());
        this.outcome = outcome;
    }

    public EventAttempt failure(FailureCategory category, FailureCode code, String errorMessage,
                                String classificationReason, String recoveryDecision) {
        this.failureCategory = category;
        this.failureCode = code;
        this.errorMessage = errorMessage;
        this.classificationReason = classificationReason;
        this.recoveryDecision = recoveryDecision;
        return this;
    }

    public EventAttempt decision(String recoveryDecision) {
        this.recoveryDecision = recoveryDecision;
        return this;
    }

    public Long getId() { return id; }
    public Long getEventDbId() { return eventDbId; }
    public int getAttemptNumber() { return attemptNumber; }
    public AttemptType getAttemptType() { return attemptType; }
    public String getWorkerId() { return workerId; }
    public Instant getStartedAt() { return startedAt; }
    public Instant getFinishedAt() { return finishedAt; }
    public Long getDurationMs() { return durationMs; }
    public AttemptOutcome getOutcome() { return outcome; }
    public FailureCategory getFailureCategory() { return failureCategory; }
    public FailureCode getFailureCode() { return failureCode; }
    public String getErrorMessage() { return errorMessage; }
    public String getClassificationReason() { return classificationReason; }
    public String getRecoveryDecision() { return recoveryDecision; }
}
