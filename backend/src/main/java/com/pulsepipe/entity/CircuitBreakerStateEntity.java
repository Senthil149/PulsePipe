package com.pulsepipe.entity;

import jakarta.persistence.*;

import java.time.Instant;

/** Read model for circuit state. All writes go through atomic SQL in CircuitBreakerService. */
@Entity
@Table(name = "circuit_breaker_states")
public class CircuitBreakerStateEntity {
    @Id
    private String destination;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private CircuitState state;
    @Column(name = "consecutive_failures")
    private int consecutiveFailures;
    @Column(name = "half_open_successes")
    private int halfOpenSuccesses;
    @Column(name = "half_open_in_flight")
    private int halfOpenInFlight;
    @Column(name = "opened_at")
    private Instant openedAt;
    @Column(name = "last_failure_at")
    private Instant lastFailureAt;
    @Column(name = "last_transition_at")
    private Instant lastTransitionAt;
    @Column(name = "last_transition_reason")
    private String lastTransitionReason;
    @Column(name = "open_count")
    private int openCount;
    @Column(name = "window_outcomes", nullable = false)
    private String windowOutcomes;
    @Column(name = "window_calls", nullable = false)
    private int windowCalls;
    @Column(name = "window_failures", nullable = false)
    private int windowFailures;

    protected CircuitBreakerStateEntity() {
    }

    public String getDestination() { return destination; }
    public CircuitState getState() { return state; }
    public int getConsecutiveFailures() { return consecutiveFailures; }
    public int getHalfOpenSuccesses() { return halfOpenSuccesses; }
    public int getHalfOpenInFlight() { return halfOpenInFlight; }
    public Instant getOpenedAt() { return openedAt; }
    public Instant getLastFailureAt() { return lastFailureAt; }
    public Instant getLastTransitionAt() { return lastTransitionAt; }
    public String getLastTransitionReason() { return lastTransitionReason; }
    public int getOpenCount() { return openCount; }
    public String getWindowOutcomes() { return windowOutcomes; }
    public int getWindowCalls() { return windowCalls; }
    public int getWindowFailures() { return windowFailures; }
}
