package com.pulsepipe.repository;

import com.pulsepipe.entity.AttemptType;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.entity.FailureCategory;
import com.pulsepipe.entity.FailureCode;
import com.pulsepipe.util.Jsons;
import com.pulsepipe.worker.ClaimedEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * All event state transitions that can race between workers. Every write is a single guarded
 * UPDATE: worker-side transitions require {@code status = 'PROCESSING' AND locked_by = :worker},
 * so a worker whose lease was reclaimed can never overwrite the newer owner's result.
 */
@Repository
public class EventStateRepository {

    /**
     * Claims up to {@code limit} due events. {@code FOR UPDATE OF e SKIP LOCKED} lets concurrent workers
     * (threads or instances) each take a disjoint set without blocking. Events whose destination
     * circuit is OPEN are skipped, and claims for HALF_OPEN destinations are capped per destination
     * to remaining probe capacity so instances do not hoard batch items that would just be deferred.
     */
    private static final String CLAIM_SQL = """
            WITH due AS (
                SELECT e.id, e.destination, e.priority, e.created_at,
                       row_number() OVER (PARTITION BY e.destination ORDER BY e.priority DESC, e.created_at) AS dest_rn,
                       c.state AS circuit_state,
                       COALESCE(c.half_open_in_flight, 0) AS in_flight
                  FROM events e
                  LEFT JOIN circuit_breaker_states c ON c.destination = e.destination
                 WHERE (e.status = 'PENDING' OR (e.status = 'RETRY_SCHEDULED' AND e.next_retry_at <= now()))
                   AND (c.state IS NULL
                        OR c.state = 'CLOSED'
                        OR (c.state = 'HALF_OPEN' AND c.half_open_in_flight < ?))
            ),
            candidates AS (
                SELECT e.id FROM due d
                JOIN events e ON e.id = d.id
                WHERE (e.status = 'PENDING' OR (e.status = 'RETRY_SCHEDULED' AND e.next_retry_at <= now()))
                  AND (d.circuit_state IS DISTINCT FROM 'HALF_OPEN'
                       OR d.dest_rn <= GREATEST(? - d.in_flight, 0))
                ORDER BY d.priority DESC, d.created_at
                LIMIT ?
                FOR UPDATE OF e SKIP LOCKED
            )
            UPDATE events ev
               SET status = 'PROCESSING', locked_by = ?, lease_expires_at = now() + make_interval(secs => ?),
                   processing_started_at = now(), updated_at = now(), circuit_probe = FALSE,
                   attempt_count = ev.attempt_count + 1
              FROM candidates
             WHERE ev.id = candidates.id
               AND ev.status IN ('PENDING', 'RETRY_SCHEDULED')
            RETURNING ev.id, ev.event_id, ev.tenant_id, ev.event_type, ev.destination, ev.payload::text AS payload,
                      ev.retry_count, ev.max_retries, ev.attempt_count, ev.next_attempt_type, ev.replay_count
            """;

    private static final RowMapper<ClaimedEvent> CLAIMED = (rs, n) -> new ClaimedEvent(
            rs.getLong("id"), rs.getObject("event_id", UUID.class), rs.getString("tenant_id"),
            rs.getString("event_type"), rs.getString("destination"), Jsons.read(rs.getString("payload")),
            rs.getInt("retry_count"), rs.getInt("max_retries"), rs.getInt("attempt_count"),
            AttemptType.valueOf(rs.getString("next_attempt_type")), rs.getInt("replay_count"));

    private final JdbcTemplate jdbc;

    public EventStateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<ClaimedEvent> claim(String workerId, int limit, long leaseSeconds) {
        return claim(workerId, limit, leaseSeconds, Integer.MAX_VALUE);
    }

    public List<ClaimedEvent> claim(String workerId, int limit, long leaseSeconds, int halfOpenMaxCalls) {
        return jdbc.query(CLAIM_SQL, CLAIMED, halfOpenMaxCalls, halfOpenMaxCalls, limit, workerId, leaseSeconds);
    }

    /**
     * Extends the processing lease strictly while the event is still PROCESSING, owned by {@code workerId},
     * and not yet expired — preventing a stalled worker from reviving a lease after expiry.
     */
    public boolean renewLease(long id, String workerId, long leaseSeconds) {
        return jdbc.update("""
                UPDATE events SET lease_expires_at = now() + make_interval(secs => ?), updated_at = now()
                 WHERE id = ? AND status = 'PROCESSING' AND locked_by = ? AND lease_expires_at > now()""",
                leaseSeconds, id, workerId) == 1;
    }

    /**
     * Refreshes leases for remaining unstarted items in a worker's active batch; rows already reclaimed
     * by another instance or whose lease has expired are skipped by PostgreSQL.
     */
    public int renewBatchLeases(Collection<Long> ids, String workerId, long leaseSeconds) {
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        return jdbc.update("""
                UPDATE events SET lease_expires_at = now() + make_interval(secs => ?), updated_at = now()
                 WHERE id = ANY (?) AND status = 'PROCESSING' AND locked_by = ? AND lease_expires_at > now()""",
                leaseSeconds, ids.toArray(new Long[0]), workerId);
    }

    /**
     * Returns remaining milliseconds on an active, worker-owned lease, or 0 if expired or lost.
     */
    public long remainingLeaseMs(long id, String workerId) {
        List<Long> rows = jdbc.queryForList("""
                SELECT GREATEST(0, FLOOR(EXTRACT(EPOCH FROM (lease_expires_at - now())) * 1000))::bigint
                  FROM events
                 WHERE id = ? AND status = 'PROCESSING' AND locked_by = ? AND lease_expires_at > now()""",
                Long.class, id, workerId);
        return rows.isEmpty() ? 0L : rows.get(0);
    }

    /** Gives an event back without consuming an attempt (e.g. circuit half-open probe slots are full). */
    public boolean release(long id, String workerId, long delayMs) {
        if (delayMs <= 0) {
            return jdbc.update("""
                    UPDATE events SET status = CASE WHEN retry_count = 0 THEN 'PENDING' ELSE 'RETRY_SCHEDULED' END,
                           next_retry_at = CASE WHEN retry_count = 0 THEN NULL ELSE now() END,
                           locked_by = NULL, lease_expires_at = NULL, circuit_probe = FALSE,
                           attempt_count = GREATEST(attempt_count - 1, 0), updated_at = now()
                     WHERE id = ? AND status = 'PROCESSING' AND locked_by = ?""", id, workerId) == 1;
        }
        return jdbc.update("""
                UPDATE events SET status = 'RETRY_SCHEDULED',
                       next_retry_at = now() + make_interval(secs => ?), locked_by = NULL, lease_expires_at = NULL,
                       circuit_probe = FALSE, attempt_count = GREATEST(attempt_count - 1, 0), updated_at = now()
                 WHERE id = ? AND status = 'PROCESSING' AND locked_by = ?""", delayMs / 1000.0, id, workerId) == 1;
    }

    public boolean markProcessed(long id, String workerId) {
        return jdbc.update("""
                UPDATE events SET status = 'PROCESSED', processed_at = now(), updated_at = now(), locked_by = NULL,
                       lease_expires_at = NULL, next_retry_at = NULL, circuit_probe = FALSE
                 WHERE id = ? AND status = 'PROCESSING' AND locked_by = ?""", id, workerId) == 1;
    }

    public boolean markFailure(long id, String workerId, EventStatus status, int retryCount, long retryDelayMs,
                               String error, FailureCategory category, FailureCode code) {
        AttemptType nextType = status == EventStatus.RETRY_SCHEDULED ? AttemptType.AUTO_RETRY : null;
        return jdbc.update("""
                UPDATE events SET status = ?, retry_count = ?,
                       next_retry_at = CASE WHEN ? = 'RETRY_SCHEDULED' THEN now() + make_interval(secs => ?) ELSE NULL END,
                       next_attempt_type = COALESCE(?, next_attempt_type),
                       last_error = ?, failure_category = ?, failure_code = ?, updated_at = now(),
                       locked_by = NULL, lease_expires_at = NULL, circuit_probe = FALSE
                 WHERE id = ? AND status = 'PROCESSING' AND locked_by = ?""",
                status.name(), retryCount, status.name(), retryDelayMs / 1000.0,
                nextType == null ? null : nextType.name(), error, category.name(), code.name(), id, workerId) == 1;
    }

    /**
     * Returns events whose processing lease expired (worker crashed or was killed) to the queue.
     * The retry budget is not consumed, but an event that keeps losing its lease is dead-lettered
     * so a poison message that crashes workers cannot loop forever. Captures whether the row held
     * a HALF_OPEN probe permit prior to clearing {@code circuit_probe}.
     */
    public List<ExpiredLease> recoverExpiredLeases(int maxLeaseLosses) {
        return jdbc.query("""
                WITH target AS (
                    SELECT id, circuit_probe AS had_probe
                      FROM events
                     WHERE status = 'PROCESSING' AND lease_expires_at < now()
                     ORDER BY lease_expires_at
                     LIMIT 500
                     FOR UPDATE SKIP LOCKED
                )
                UPDATE events e
                   SET status = CASE WHEN e.attempt_count >= e.max_retries + ? THEN 'DEAD_LETTER' ELSE 'PENDING' END,
                       last_error = CASE WHEN e.attempt_count >= e.max_retries + ? THEN 'Processing lease expired repeatedly; worker crash suspected'
                                         ELSE e.last_error END,
                       locked_by = NULL, lease_expires_at = NULL, next_retry_at = NULL,
                       circuit_probe = FALSE, updated_at = now()
                  FROM target
                 WHERE e.id = target.id
                RETURNING e.id, e.event_id, e.event_type, e.destination, e.attempt_count, e.next_attempt_type, e.status,
                          e.processing_started_at, target.had_probe
                """, (rs, n) -> new ExpiredLease(rs.getLong("id"), rs.getObject("event_id", UUID.class),
                rs.getString("event_type"), rs.getString("destination"), rs.getInt("attempt_count"),
                AttemptType.valueOf(rs.getString("next_attempt_type")), EventStatus.valueOf(rs.getString("status")),
                rs.getTimestamp("processing_started_at").toInstant(), rs.getBoolean("had_probe")),
                maxLeaseLosses, maxLeaseLosses);
    }

    /** Requeues replayable events with a fresh retry budget. Returns the ids actually requeued. */
    public List<Long> requeue(Collection<Long> ids, Collection<EventStatus> fromStatuses, AttemptType attemptType) {
        return requeue(ids, fromStatuses, attemptType, null);
    }

    /** Requeues replayable events with a fresh retry budget and records replay actor/timestamp. */
    public List<Long> requeue(Collection<Long> ids, Collection<EventStatus> fromStatuses, AttemptType attemptType, String actor) {
        if (ids.isEmpty()) {
            return List.of();
        }
        String statuses = String.join(",", fromStatuses.stream().map(s -> "'" + s.name() + "'").toList());
        String replayedBy = actor != null && actor.length() > 64 ? actor.substring(0, 64) : actor;
        return jdbc.queryForList("""
                UPDATE events SET status = 'PENDING', retry_count = 0, replay_count = replay_count + 1,
                       next_attempt_type = ?, next_retry_at = NULL, locked_by = NULL, lease_expires_at = NULL,
                       last_replayed_at = now(), last_replayed_by = ?, updated_at = now()
                 WHERE id = ANY (?) AND status IN (""" + statuses + ") RETURNING id",
                Long.class, attemptType.name(), replayedBy, ids.toArray(new Long[0]));
    }

    /**
     * After a destination recovers, waiting events become due in a staggered way
     * ({@code ratePerSecond}) instead of all at once, avoiding a thundering herd.
     */
    public int resumeDestination(String destination, int ratePerSecond, int limit) {
        return jdbc.update("""
                WITH waiting AS (
                    SELECT id, row_number() OVER (ORDER BY priority DESC, created_at) AS rn
                      FROM events WHERE destination = ? AND status = 'RETRY_SCHEDULED'
                     ORDER BY priority DESC, created_at LIMIT ?
                )
                UPDATE events e SET next_retry_at = now() + make_interval(secs => (waiting.rn - 1) / ?::double precision),
                       updated_at = now()
                  FROM waiting WHERE e.id = waiting.id""", destination, limit, Math.max(1, ratePerSecond));
    }

    public long countWaitingFor(String destination) {
        Long n = jdbc.queryForObject("""
                SELECT count(*) FROM events WHERE destination = ? AND status IN ('PENDING', 'RETRY_SCHEDULED')""",
                Long.class, destination);
        return n == null ? 0 : n;
    }

    public record ExpiredLease(long id, UUID eventId, String eventType, String destination, int attemptNumber,
                               AttemptType attemptType, EventStatus newStatus, java.time.Instant startedAt,
                               boolean circuitProbe) {
        public ExpiredLease(long id, UUID eventId, String eventType, String destination, int attemptNumber,
                            AttemptType attemptType, EventStatus newStatus, java.time.Instant startedAt) {
            this(id, eventId, eventType, destination, attemptNumber, attemptType, newStatus, startedAt, false);
        }
    }
}
