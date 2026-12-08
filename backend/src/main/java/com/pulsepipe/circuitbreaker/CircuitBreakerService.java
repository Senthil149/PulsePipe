package com.pulsepipe.circuitbreaker;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.CircuitState;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Destination-scoped circuit breaker whose state lives in PostgreSQL, so every worker thread and every
 * application instance sees the same state. Each transition is a single conditional UPDATE
 * ({@code ... WHERE state = 'CLOSED' AND consecutive_failures >= threshold}); when several workers race,
 * exactly one UPDATE matches, so each transition happens (and is reported) exactly once.
 *
 * <pre>
 * CLOSED --(threshold consecutive transient failures)--> OPEN
 * OPEN   --(open duration elapsed)--------------------> HALF_OPEN
 * HALF_OPEN --(N successful probes)-------------------> CLOSED
 * HALF_OPEN --(probe fails)---------------------------> OPEN
 * </pre>
 *
 * Only TRANSIENT failures count: a 422 proves the destination is up, so it counts as a success for
 * the breaker even though the event itself is quarantined.
 */
@Service
public class CircuitBreakerService {
    private final JdbcTemplate jdbc;
    private final PulsePipeProperties.Circuit cfg;
    private final CircuitTransitionHandler transitions;

    public CircuitBreakerService(JdbcTemplate jdbc, PulsePipeProperties props, CircuitTransitionHandler transitions) {
        this.jdbc = jdbc;
        this.cfg = props.circuit();
        this.transitions = transitions;
    }

    public CircuitPermit acquire(String destination) {
        List<String> states = jdbc.queryForList("SELECT state FROM circuit_breaker_states WHERE destination = ?",
                String.class, destination);
        if (states.isEmpty()) {
            jdbc.update("INSERT INTO circuit_breaker_states (destination) VALUES (?) ON CONFLICT DO NOTHING", destination);
            return CircuitPermit.CLOSED;
        }
        CircuitState state = CircuitState.valueOf(states.get(0));
        if (state == CircuitState.CLOSED) {
            return CircuitPermit.CLOSED;
        }
        if (state == CircuitState.OPEN) {
            tryHalfOpen(destination); // only one caller wins; everyone then competes for probe slots below
        }
        int granted = jdbc.update("""
                UPDATE circuit_breaker_states SET half_open_in_flight = half_open_in_flight + 1
                 WHERE destination = ? AND state = 'HALF_OPEN' AND half_open_in_flight < ?""",
                destination, cfg.halfOpenMaxCalls());
        if (granted == 1) {
            return CircuitPermit.halfOpenProbe();
        }
        // The state may have moved to CLOSED between our read and the update.
        List<String> now = jdbc.queryForList("SELECT state FROM circuit_breaker_states WHERE destination = ?", String.class, destination);
        String current = now.isEmpty() ? "CLOSED" : now.get(0);
        return switch (current) {
            case "CLOSED" -> CircuitPermit.CLOSED;
            case "OPEN" -> CircuitPermit.rejected("circuit open");
            default -> CircuitPermit.rejected("half-open probe limit reached");
        };
    }

    /** OPEN -> HALF_OPEN once the open duration has elapsed. Safe to call from any thread. */
    public boolean tryHalfOpen(String destination) {
        int moved = jdbc.update("""
                UPDATE circuit_breaker_states
                   SET state = 'HALF_OPEN', half_open_in_flight = 0, half_open_successes = 0, last_transition_at = now(),
                       last_transition_reason = ?
                 WHERE destination = ? AND state = 'OPEN' AND opened_at <= now() - make_interval(secs => ?)""",
                "Open for " + cfg.openDurationSeconds() + "s; allowing up to " + cfg.halfOpenMaxCalls() + " probe requests",
                destination, cfg.openDurationSeconds());
        if (moved == 1) {
            transitions.onTransition(new CircuitTransition(destination, CircuitState.OPEN, CircuitState.HALF_OPEN,
                    "open duration of " + cfg.openDurationSeconds() + "s elapsed"));
            return true;
        }
        return false;
    }

    public void onSuccess(String destination, boolean probe) {
        if (!probe) {
            jdbc.update("""
                    UPDATE circuit_breaker_states SET consecutive_failures = 0
                     WHERE destination = ? AND state = 'CLOSED' AND consecutive_failures > 0""", destination);
            return;
        }
        List<Integer> successes = jdbc.queryForList("""
                UPDATE circuit_breaker_states
                   SET half_open_in_flight = GREATEST(half_open_in_flight - 1, 0), half_open_successes = half_open_successes + 1
                 WHERE destination = ? AND state = 'HALF_OPEN'
                RETURNING half_open_successes""", Integer.class, destination);
        if (!successes.isEmpty() && successes.get(0) >= cfg.halfOpenSuccessThreshold()) {
            String reason = successes.get(0) + " consecutive successful probe(s)";
            int closed = jdbc.update("""
                    UPDATE circuit_breaker_states
                       SET state = 'CLOSED', consecutive_failures = 0, half_open_in_flight = 0, half_open_successes = 0,
                           opened_at = NULL, last_transition_at = now(), last_transition_reason = ?
                     WHERE destination = ? AND state = 'HALF_OPEN'""", reason, destination);
            if (closed == 1) {
                transitions.onTransition(new CircuitTransition(destination, CircuitState.HALF_OPEN, CircuitState.CLOSED, reason));
            }
        }
    }

    public void onFailure(String destination, boolean probe, boolean transientFailure, String error) {
        if (!transientFailure) {
            onSuccess(destination, probe); // the destination answered; it is reachable
            return;
        }
        if (probe) {
            String reason = "half-open probe failed: " + truncate(error);
            int reopened = jdbc.update("""
                    UPDATE circuit_breaker_states
                       SET state = 'OPEN', opened_at = now(), half_open_in_flight = 0, half_open_successes = 0,
                           last_failure_at = now(), open_count = open_count + 1, last_transition_at = now(),
                           last_transition_reason = ?
                     WHERE destination = ? AND state = 'HALF_OPEN'""", reason, destination);
            if (reopened == 1) {
                transitions.onTransition(new CircuitTransition(destination, CircuitState.HALF_OPEN, CircuitState.OPEN, reason));
            }
            return;
        }
        List<Integer> failures = jdbc.queryForList("""
                UPDATE circuit_breaker_states SET consecutive_failures = consecutive_failures + 1, last_failure_at = now()
                 WHERE destination = ? AND state = 'CLOSED'
                RETURNING consecutive_failures""", Integer.class, destination);
        if (!failures.isEmpty() && failures.get(0) >= cfg.failureThreshold()) {
            String reason = failures.get(0) + " consecutive transient failures (threshold " + cfg.failureThreshold()
                    + "); last error: " + truncate(error);
            int opened = jdbc.update("""
                    UPDATE circuit_breaker_states
                       SET state = 'OPEN', opened_at = now(), open_count = open_count + 1, last_transition_at = now(),
                           last_transition_reason = ?
                     WHERE destination = ? AND state = 'CLOSED' AND consecutive_failures >= ?""",
                    reason, destination, cfg.failureThreshold());
            if (opened == 1) {
                transitions.onTransition(new CircuitTransition(destination, CircuitState.CLOSED, CircuitState.OPEN, reason));
            }
        }
    }

    /** Returns a probe permit that was granted but never used (e.g. the worker lost its lease). */
    public void releaseProbe(String destination) {
        jdbc.update("""
                UPDATE circuit_breaker_states SET half_open_in_flight = GREATEST(half_open_in_flight - 1, 0)
                 WHERE destination = ? AND state = 'HALF_OPEN'""", destination);
    }

    /** Periodic maintenance: promote OPEN circuits whose timeout elapsed, and free probe slots leaked by crashed workers. */
    public void maintain() {
        List<String> due = jdbc.queryForList("""
                SELECT destination FROM circuit_breaker_states
                 WHERE state = 'OPEN' AND opened_at <= now() - make_interval(secs => ?)""", String.class, cfg.openDurationSeconds());
        due.forEach(this::tryHalfOpen);
        jdbc.update("""
                UPDATE circuit_breaker_states SET half_open_in_flight = 0, last_transition_at = now()
                 WHERE state = 'HALF_OPEN' AND half_open_in_flight > 0
                   AND last_transition_at < now() - make_interval(secs => ?)""", Math.max(30, cfg.openDurationSeconds() * 2));
    }

    /** Administrative reset used by tests and the dashboard "force close" control. */
    public void forceClose(String destination, String actor) {
        int closed = jdbc.update("""
                UPDATE circuit_breaker_states
                   SET state = 'CLOSED', consecutive_failures = 0, half_open_in_flight = 0, half_open_successes = 0,
                       opened_at = NULL, last_transition_at = now(), last_transition_reason = ?
                 WHERE destination = ? AND state <> 'CLOSED'""", "Manually closed by " + actor, destination);
        if (closed == 1) {
            transitions.onTransition(new CircuitTransition(destination, CircuitState.OPEN, CircuitState.CLOSED, "manually closed by " + actor));
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }
}
