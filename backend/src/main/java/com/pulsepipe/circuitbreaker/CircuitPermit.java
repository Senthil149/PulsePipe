package com.pulsepipe.circuitbreaker;

/**
 * Outcome of asking the circuit breaker for permission to call a destination.
 * {@code probe} is true when the call is one of the limited HALF_OPEN test requests.
 */
public record CircuitPermit(boolean allowed, boolean probe, String reason) {
    public static final CircuitPermit CLOSED = new CircuitPermit(true, false, "circuit closed");

    public static CircuitPermit halfOpenProbe() {
        return new CircuitPermit(true, true, "half-open probe");
    }

    public static CircuitPermit rejected(String reason) {
        return new CircuitPermit(false, false, reason);
    }
}
