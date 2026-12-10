package com.pulsepipe.analytics;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.dto.OpsDtos;
import com.pulsepipe.entity.CircuitBreakerStateEntity;
import com.pulsepipe.entity.CircuitState;
import com.pulsepipe.repository.CircuitBreakerStateRepository;
import com.pulsepipe.worker.WorkerRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Every number on the dashboard comes from one of these queries; nothing is hardcoded. */
@Service
public class AnalyticsService {
    private final JdbcTemplate jdbc;
    private final WorkerRegistry workers;
    private final CircuitBreakerStateRepository circuits;
    private final PulsePipeProperties props;

    public AnalyticsService(JdbcTemplate jdbc, WorkerRegistry workers, CircuitBreakerStateRepository circuits,
                            PulsePipeProperties props) {
        this.jdbc = jdbc;
        this.workers = workers;
        this.circuits = circuits;
        this.props = props;
    }

    @Transactional(readOnly = true)
    public AnalyticsDtos.Overview overview() {
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (String s : List.of("PENDING", "PROCESSING", "RETRY_SCHEDULED", "PROCESSED", "FAILED", "DEAD_LETTER", "QUARANTINED")) {
            byStatus.put(s, 0L);
        }
        jdbc.query("SELECT status, count(*) AS n FROM events GROUP BY status",
                rs -> { byStatus.put(rs.getString("status"), rs.getLong("n")); });
        long total = byStatus.values().stream().mapToLong(Long::longValue).sum();
        long processed = byStatus.get("PROCESSED");
        long deadLetter = byStatus.get("DEAD_LETTER");
        long failed = byStatus.get("FAILED");
        long quarantined = byStatus.get("QUARANTINED");
        long terminal = processed + deadLetter + failed + quarantined;

        Map<String, Object> latency = jdbc.queryForMap("""
                SELECT avg(extract(epoch FROM processed_at - created_at) * 1000) AS avg_ms,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM processed_at - created_at) * 1000) AS p95_ms,
                       count(*) FILTER (WHERE processed_at > now() - interval '5 minutes') AS last5
                  FROM events WHERE processed_at > now() - interval '15 minutes'""");
        Map<String, Object> recovery = jdbc.queryForMap("""
                SELECT count(*) FILTER (WHERE status = 'PROCESSED') AS recovered,
                       count(*) FILTER (WHERE status IN ('PROCESSED','DEAD_LETTER','FAILED','QUARANTINED')) AS settled
                  FROM events WHERE last_error IS NOT NULL""");
        Map<String, Object> attempts = jdbc.queryForMap("""
                SELECT count(*) AS total, count(*) FILTER (WHERE attempt_type = 'AUTO_RETRY') AS retries
                  FROM event_attempts WHERE finished_at > now() - interval '1 hour'""");
        long openIncidents = count("SELECT count(*) FROM incidents WHERE status <> 'RESOLVED'");
        long pendingApprovals = count("SELECT count(*) FROM recovery_approvals WHERE decision IS NULL");
        long recovered = num(recovery.get("recovered")).longValue();
        long settled = num(recovery.get("settled")).longValue();

        return new AnalyticsDtos.Overview(Instant.now(), total, byStatus, processed, failed,
                byStatus.get("PENDING"), byStatus.get("PROCESSING"), byStatus.get("RETRY_SCHEDULED"), deadLetter, quarantined,
                terminal == 0 ? null : round(100.0 * processed / terminal),
                settled == 0 ? null : round(100.0 * recovered / settled),
                nullableRound(latency.get("avg_ms")), nullableRound(latency.get("p95_ms")),
                num(attempts.get("retries")).longValue(), num(attempts.get("total")).longValue(),
                round(num(latency.get("last5")).doubleValue() / 5.0),
                openIncidents, pendingApprovals, workers.snapshot(), circuitStates());
    }

    @Transactional(readOnly = true)
    public List<OpsDtos.CircuitDto> circuitStates() {
        Map<String, Long> waiting = new LinkedHashMap<>();
        jdbc.query("SELECT destination, count(*) AS n FROM events WHERE status IN ('PENDING','RETRY_SCHEDULED') GROUP BY destination",
                rs -> { waiting.put(rs.getString("destination"), rs.getLong("n")); });
        long openSeconds = props.circuit().openDurationSeconds();
        return circuits.findAllByOrderByDestinationAsc().stream().map(c -> toDto(c, openSeconds, waiting.getOrDefault(c.getDestination(), 0L))).toList();
    }

    private OpsDtos.CircuitDto toDto(CircuitBreakerStateEntity c, long openSeconds, long waiting) {
        Instant retryAt = c.getState() == CircuitState.OPEN && c.getOpenedAt() != null ? c.getOpenedAt().plusSeconds(openSeconds) : null;
        double failureRate = c.getWindowCalls() <= 0 ? 0.0 : round(100.0 * c.getWindowFailures() / c.getWindowCalls());
        return new OpsDtos.CircuitDto(c.getDestination(), c.getState().name(), c.getConsecutiveFailures(),
                c.getHalfOpenSuccesses(), c.getHalfOpenInFlight(), c.getOpenedAt(), c.getLastFailureAt(),
                c.getLastTransitionAt(), c.getLastTransitionReason(), c.getOpenCount(), retryAt,
                props.circuit().failureThreshold(), openSeconds, waiting,
                props.circuit().slidingWindowSize(), props.circuit().minimumCalls(),
                props.circuit().failureRateThresholdPercent(), c.getWindowCalls(), c.getWindowFailures(), failureRate);
    }

    /** Per-minute (or coarser) throughput series with zero-filled gaps. */
    @Transactional(readOnly = true)
    public List<AnalyticsDtos.TimeBucket> throughput(int minutes, int bucketSeconds) {
        int m = Math.max(5, Math.min(minutes, 24 * 60));
        int b = Math.max(10, Math.min(bucketSeconds, 3600));
        return jdbc.query("""
                WITH buckets AS (
                    SELECT generate_series(to_timestamp(floor(extract(epoch FROM now() - make_interval(mins => ?)) / ?) * ?),
                                           now(), make_interval(secs => ?)) AS b
                ),
                ing AS (SELECT to_timestamp(floor(extract(epoch FROM created_at) / ?) * ?) AS b, count(*) n
                          FROM events WHERE created_at > now() - make_interval(mins => ?) - make_interval(secs => ?) GROUP BY 1),
                pro AS (SELECT to_timestamp(floor(extract(epoch FROM processed_at) / ?) * ?) AS b, count(*) n
                          FROM events WHERE processed_at > now() - make_interval(mins => ?) - make_interval(secs => ?) GROUP BY 1),
                att AS (SELECT to_timestamp(floor(extract(epoch FROM finished_at) / ?) * ?) AS b,
                               count(*) FILTER (WHERE outcome = 'FAILURE') AS failed,
                               count(*) FILTER (WHERE attempt_type = 'AUTO_RETRY') AS retries
                          FROM event_attempts WHERE finished_at > now() - make_interval(mins => ?) - make_interval(secs => ?) GROUP BY 1)
                SELECT buckets.b, coalesce(ing.n, 0) ingested, coalesce(pro.n, 0) processed,
                       coalesce(att.failed, 0) failed, coalesce(att.retries, 0) retries
                  FROM buckets LEFT JOIN ing ON ing.b = buckets.b LEFT JOIN pro ON pro.b = buckets.b LEFT JOIN att ON att.b = buckets.b
                 ORDER BY buckets.b""",
                (rs, n) -> new AnalyticsDtos.TimeBucket(rs.getTimestamp("b").toInstant(), rs.getLong("ingested"),
                        rs.getLong("processed"), rs.getLong("failed"), rs.getLong("retries")),
                m, b, b, b, b, b, m, b, b, b, m, b, b, b, m, b);
    }

    @Transactional(readOnly = true)
    public AnalyticsDtos.Breakdown breakdown(int hours) {
        int h = Math.max(1, Math.min(hours, 24 * 30));
        String rowSql = """
                SELECT %s AS k, count(*) total,
                       count(*) FILTER (WHERE status = 'PROCESSED') processed,
                       count(*) FILTER (WHERE status = 'FAILED') failed,
                       count(*) FILTER (WHERE status = 'DEAD_LETTER') dlq,
                       count(*) FILTER (WHERE status = 'QUARANTINED') quarantined,
                       count(*) FILTER (WHERE status IN ('PENDING','RETRY_SCHEDULED','PROCESSING')) pending,
                       avg(extract(epoch FROM processed_at - created_at) * 1000) FILTER (WHERE processed_at IS NOT NULL) avg_ms
                  FROM events WHERE created_at > now() - make_interval(hours => ?) GROUP BY 1 ORDER BY total DESC""";
        var mapper = (org.springframework.jdbc.core.RowMapper<AnalyticsDtos.BreakdownRow>) (rs, n) -> new AnalyticsDtos.BreakdownRow(
                rs.getString("k"), rs.getLong("total"), rs.getLong("processed"), rs.getLong("failed"), rs.getLong("dlq"),
                rs.getLong("quarantined"), rs.getLong("pending"), nullableRound(rs.getObject("avg_ms")));
        List<AnalyticsDtos.BreakdownRow> byType = jdbc.query(rowSql.formatted("event_type"), mapper, h);
        List<AnalyticsDtos.BreakdownRow> byDest = jdbc.query(rowSql.formatted("destination"), mapper, h);
        List<AnalyticsDtos.CodeCount> codes = jdbc.query("""
                SELECT failure_code, failure_category, count(*) n FROM event_attempts
                 WHERE outcome = 'FAILURE' AND finished_at > now() - make_interval(hours => ?)
                 GROUP BY 1, 2 ORDER BY n DESC""",
                (rs, n) -> new AnalyticsDtos.CodeCount(rs.getString(1), rs.getString(2), rs.getLong(3)), h);
        List<AnalyticsDtos.AttemptStats> byAttempt = jdbc.query("""
                SELECT attempt_type, count(*) total, count(*) FILTER (WHERE outcome = 'SUCCESS') ok,
                       count(*) FILTER (WHERE outcome = 'FAILURE') ko
                  FROM event_attempts WHERE finished_at > now() - make_interval(hours => ?) GROUP BY 1 ORDER BY total DESC""",
                (rs, n) -> new AnalyticsDtos.AttemptStats(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4)), h);
        Map<String, Object> pct = jdbc.queryForMap("""
                SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY d) p50, percentile_cont(0.9) WITHIN GROUP (ORDER BY d) p90,
                       percentile_cont(0.95) WITHIN GROUP (ORDER BY d) p95, percentile_cont(0.99) WITHIN GROUP (ORDER BY d) p99
                  FROM (SELECT duration_ms d FROM event_attempts WHERE outcome = 'SUCCESS'
                          AND finished_at > now() - make_interval(hours => ?)) x""", h);
        Map<String, Double> percentiles = new LinkedHashMap<>();
        pct.forEach((k, v) -> percentiles.put(k, nullableRound(v)));
        return new AnalyticsDtos.Breakdown(h, byType, byDest, codes, byAttempt, percentiles);
    }

    private long count(String sql) {
        Long n = jdbc.queryForObject(sql, Long.class);
        return n == null ? 0 : n;
    }

    private static Number num(Object o) {
        return o == null ? 0 : (Number) o;
    }

    private static double round(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    private static Double nullableRound(Object o) {
        return o == null ? null : round(((Number) o).doubleValue());
    }

    @SuppressWarnings("unused")
    private static Instant ts(Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
