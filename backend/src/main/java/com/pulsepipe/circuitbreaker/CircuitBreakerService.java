package com.pulsepipe.circuitbreaker;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.CircuitState;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Destination-scoped rolling-window circuit breaker stored in PostgreSQL, so every worker thread
 * and every application instance sees and mutates the same state safely.
 *
 * <pre>
 * CLOSED    --(windowCalls >= minimumCalls && failureRate >= threshold%)--> OPEN
 * OPEN      --(open duration elapsed)-------------------------------------> HALF_OPEN
 * HALF_OPEN --(N successful probes)---------------------------------------> CLOSED
 * HALF_OPEN --(transient probe failure)-----------------------------------> OPEN
 * </pre>
 *
 * Only eligible destination outcomes count: local validation errors and permanent rejections
 * never pollute the failure-rate window and never count as healthy probes.
 */
@Service
public class CircuitBreakerService {
    private static final RowMapper<CircuitRow> ROW_MAPPER = (rs, n) -> new CircuitRow(
            CircuitState.valueOf(rs.getString("state")),
            rs.getInt("consecutive_failures"),
            rs.getInt("half_open_successes"),
            rs.getInt("half_open_in_flight"),
            rs.getString("window_outcomes"));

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
            tryHalfOpen(destination);
        }
        int granted = jdbc.update("""
                UPDATE circuit_breaker_states SET half_open_in_flight = half_open_in_flight + 1
                 WHERE destination = ? AND state = 'HALF_OPEN' AND half_open_in_flight < ?""",
                destination, cfg.halfOpenMaxCalls());
        if (granted == 1) {
            return CircuitPermit.halfOpenProbe();
        }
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
                   SET state = 'HALF_OPEN', half_open_in_flight = 0, half_open_successes = 0,
                       window_outcomes = '', window_calls = 0, window_failures = 0,
                       last_transition_at = now(), last_transition_reason = ?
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

    @Transactional
    public void onSuccess(String destination, boolean probe) {
        CircuitRow row = ensureAndLock(destination);
        if (row.state() == CircuitState.CLOSED) {
            recordClosedOutcome(destination, row, false, null);
            return;
        }
        if (row.state() == CircuitState.HALF_OPEN && probe) {
            int nextSuccesses = row.halfOpenSuccesses() + 1;
            if (nextSuccesses >= cfg.halfOpenSuccessThreshold()) {
                String reason = nextSuccesses + " consecutive successful probe(s)";
                jdbc.update("""
                        UPDATE circuit_breaker_states
                           SET state = 'CLOSED', consecutive_failures = 0, half_open_in_flight = 0, half_open_successes = 0,
                               window_outcomes = '', window_calls = 0, window_failures = 0,
                               opened_at = NULL, last_transition_at = now(), last_transition_reason = ?
                         WHERE destination = ?""", reason, destination);
                transitions.onTransition(new CircuitTransition(destination, CircuitState.HALF_OPEN, CircuitState.CLOSED, reason));
            } else {
                jdbc.update("""
                        UPDATE circuit_breaker_states
                           SET half_open_in_flight = GREATEST(half_open_in_flight - 1, 0),
                               half_open_successes = half_open_successes + 1
                         WHERE destination = ?""", destination);
            }
        }
    }

    @Transactional
    public void onFailure(String destination, boolean probe, boolean transientFailure, String error) {
        if (!transientFailure) {
            onNeutral(destination, probe);
            return;
        }
        CircuitRow row = ensureAndLock(destination);
        if (row.state() == CircuitState.CLOSED) {
            recordClosedOutcome(destination, row, true, error);
            return;
        }
        if (row.state() == CircuitState.HALF_OPEN && probe) {
            String reason = "half-open probe failed: " + truncate(error);
            jdbc.update("""
                    UPDATE circuit_breaker_states
                       SET state = 'OPEN', opened_at = now(), half_open_in_flight = 0, half_open_successes = 0,
                           window_outcomes = '', window_calls = 0, window_failures = 0,
                           last_failure_at = now(), open_count = open_count + 1, last_transition_at = now(),
                           last_transition_reason = ?
                     WHERE destination = ?""", reason, destination);
            transitions.onTransition(new CircuitTransition(destination, CircuitState.HALF_OPEN, CircuitState.OPEN, reason));
        }
    }

    /**
     * Records a neutral outcome (e.g. local payload validation failure or permanent 4xx rejection):
     * never alters CLOSED window health, and in HALF_OPEN releases the probe slot without counting
     * toward recovery or reopening.
     */
    @Transactional
    public void onNeutral(String destination, boolean probe) {
        if (!probe) {
            return;
        }
        CircuitRow row = ensureAndLock(destination);
        if (row.state() == CircuitState.HALF_OPEN) {
            jdbc.update("""
                    UPDATE circuit_breaker_states
                       SET half_open_in_flight = GREATEST(half_open_in_flight - 1, 0)
                     WHERE destination = ?""", destination);
        }
    }

    /** Returns a probe permit that was granted but never used (e.g. the worker lost its lease). */
    @Transactional
    public void releaseProbe(String destination) {
        onNeutral(destination, true);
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
    @Transactional
    public void forceClose(String destination, String actor) {
        List<CircuitRow> rows = jdbc.query("""
                SELECT state, consecutive_failures, half_open_successes, half_open_in_flight, window_outcomes
                  FROM circuit_breaker_states WHERE destination = ? FOR UPDATE""", ROW_MAPPER, destination);
        if (rows.isEmpty() || rows.get(0).state() == CircuitState.CLOSED) {
            return;
        }
        CircuitState previous = rows.get(0).state();
        jdbc.update("""
                UPDATE circuit_breaker_states
                   SET state = 'CLOSED', consecutive_failures = 0, half_open_in_flight = 0, half_open_successes = 0,
                       window_outcomes = '', window_calls = 0, window_failures = 0,
                       opened_at = NULL, last_transition_at = now(), last_transition_reason = ?
                 WHERE destination = ?""", "Manually closed by " + actor, destination);
        transitions.onTransition(new CircuitTransition(destination, previous, CircuitState.CLOSED, "manually closed by " + actor));
    }

    private CircuitRow ensureAndLock(String destination) {
        List<CircuitRow> rows = jdbc.query("""
                SELECT state, consecutive_failures, half_open_successes, half_open_in_flight, window_outcomes
                  FROM circuit_breaker_states WHERE destination = ? FOR UPDATE""", ROW_MAPPER, destination);
        if (!rows.isEmpty()) {
            return rows.get(0);
        }
        jdbc.update("INSERT INTO circuit_breaker_states (destination) VALUES (?) ON CONFLICT DO NOTHING", destination);
        return jdbc.queryForObject("""
                SELECT state, consecutive_failures, half_open_successes, half_open_in_flight, window_outcomes
                  FROM circuit_breaker_states WHERE destination = ? FOR UPDATE""", ROW_MAPPER, destination);
    }

    private void recordClosedOutcome(String destination, CircuitRow row, boolean failure, String error) {
        RollingOutcomeWindow.Snapshot next = RollingOutcomeWindow.append(row.windowOutcomes(), cfg.slidingWindowSize(), failure);
        int nextConsecutive = failure ? row.consecutiveFailures() + 1 : 0;
        if (failure && next.meetsThreshold(cfg.minimumCalls(), cfg.failureRateThresholdPercent())) {
            String reason = String.format("%d/%d failed (%.1f%% >= %d%% threshold); last error: %s",
                    next.failures(), next.calls(), next.failureRatePercent(), cfg.failureRateThresholdPercent(), truncate(error));
            jdbc.update("""
                    UPDATE circuit_breaker_states
                       SET state = 'OPEN', consecutive_failures = ?,
                           window_outcomes = '', window_calls = 0, window_failures = 0,
                           opened_at = now(), last_failure_at = now(), open_count = open_count + 1,
                           last_transition_at = now(), last_transition_reason = ?
                     WHERE destination = ?""", nextConsecutive, reason, destination);
            transitions.onTransition(new CircuitTransition(destination, CircuitState.CLOSED, CircuitState.OPEN, reason));
            return;
        }
        jdbc.update("""
                UPDATE circuit_breaker_states
                   SET consecutive_failures = ?, window_outcomes = ?, window_calls = ?, window_failures = ?,
                       last_failure_at = CASE WHEN ? THEN now() ELSE last_failure_at END
                 WHERE destination = ?""",
                nextConsecutive, next.outcomes(), next.calls(), next.failures(), failure, destination);
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        return s.length() > 160 ? s.substring(0, 160) + "…" : s;
    }

    private record CircuitRow(CircuitState state, int consecutiveFailures, int halfOpenSuccesses,
                              int halfOpenInFlight, String windowOutcomes) {
    }
}
