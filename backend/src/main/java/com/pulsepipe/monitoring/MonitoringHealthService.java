package com.pulsepipe.monitoring;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.integration.webhook.WebhookSecretCipher;
import com.pulsepipe.worker.WorkerPool;
import com.pulsepipe.worker.WorkerRegistry;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.Status;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Evaluates health for PulsePipe core subsystems (worker pool, lease recovery backlog, and
 * webhook cryptographic readiness) without exposing secrets, payloads, or credentials.
 */
@Service
public class MonitoringHealthService {
    public static final Status DEGRADED = new Status("DEGRADED");
    static final long DOWN_EXPIRED_COUNT_THRESHOLD = 50L;
    static final Duration STARTUP_GRACE_PERIOD = Duration.ofSeconds(15);

    private final PulsePipeProperties props;
    private final WorkerPool workerPool;
    private final WorkerRegistry workerRegistry;
    private final JdbcTemplate jdbc;
    private final WebhookSecretCipher cipher;

    public MonitoringHealthService(PulsePipeProperties props,
                                   WorkerPool workerPool,
                                   WorkerRegistry workerRegistry,
                                   JdbcTemplate jdbc,
                                   WebhookSecretCipher cipher) {
        this.props = props;
        this.workerPool = workerPool;
        this.workerRegistry = workerRegistry;
        this.jdbc = jdbc;
        this.cipher = cipher;
    }

    public Health evaluateWorkerPool() {
        if (!props.worker().enabled()) {
            return Health.up()
                    .withDetail("enabled", false)
                    .withDetail("state", "DISABLED")
                    .build();
        }
        boolean running = workerPool.isRunning();
        int expectedWorkers = Math.max(1, props.worker().count());
        List<WorkerRegistry.WorkerSnapshot> workers = workerRegistry.snapshot();
        long total = workers.size();

        if (!running) {
            return Health.down()
                    .withDetail("enabled", true)
                    .withDetail("running", false)
                    .withDetail("expectedWorkers", expectedWorkers)
                    .withDetail("totalWorkers", total)
                    .withDetail("healthyWorkers", 0L)
                    .withDetail("reason", "WorkerPool is stopped")
                    .build();
        }

        Instant now = Instant.now();
        Instant startedAt = workerPool.getStartedAt();
        boolean inStartupGrace = startedAt != null && !startedAt.isAfter(now)
                && Duration.between(startedAt, now).compareTo(STARTUP_GRACE_PERIOD) < 0;

        if (total == 0) {
            if (inStartupGrace) {
                return Health.status(DEGRADED)
                        .withDetail("enabled", true)
                        .withDetail("running", true)
                        .withDetail("expectedWorkers", expectedWorkers)
                        .withDetail("totalWorkers", 0L)
                        .withDetail("healthyWorkers", 0L)
                        .withDetail("startupGrace", true)
                        .withDetail("reason", "Worker pool starting; awaiting worker registration")
                        .build();
            }
            return Health.down()
                    .withDetail("enabled", true)
                    .withDetail("running", true)
                    .withDetail("expectedWorkers", expectedWorkers)
                    .withDetail("totalWorkers", 0L)
                    .withDetail("healthyWorkers", 0L)
                    .withDetail("startupGrace", false)
                    .withDetail("reason", "No workers registered while WorkerPool is running")
                    .build();
        }

        long healthy = 0L;
        long starting = 0L;
        long staleStarting = 0L;
        long stalled = 0L;
        for (WorkerRegistry.WorkerSnapshot w : workers) {
            if ("STARTING".equals(w.state())) {
                boolean freshStarting = inStartupGrace
                        && (w.lastHeartbeat() == null || !w.lastHeartbeat().isBefore(now.minus(STARTUP_GRACE_PERIOD)));
                if (freshStarting) {
                    starting++;
                } else {
                    staleStarting++;
                }
            } else if (!"STOPPED".equals(w.state()) && w.healthy()) {
                healthy++;
            } else {
                stalled++;
            }
        }

        if (healthy == 0) {
            if (starting > 0 && inStartupGrace) {
                return Health.status(DEGRADED)
                        .withDetail("enabled", true)
                        .withDetail("running", true)
                        .withDetail("expectedWorkers", expectedWorkers)
                        .withDetail("totalWorkers", total)
                        .withDetail("healthyWorkers", 0L)
                        .withDetail("startingWorkers", starting)
                        .withDetail("startupGrace", true)
                        .withDetail("reason", "Workers are still starting")
                        .build();
            }
            return Health.down()
                    .withDetail("enabled", true)
                    .withDetail("running", true)
                    .withDetail("expectedWorkers", expectedWorkers)
                    .withDetail("totalWorkers", total)
                    .withDetail("healthyWorkers", 0L)
                    .withDetail("staleStartingWorkers", staleStarting)
                    .withDetail("stalledWorkers", stalled)
                    .withDetail("startupGrace", false)
                    .withDetail("reason", staleStarting > 0 && stalled == 0
                            ? "All workers stuck in STARTING state"
                            : "All workers stalled")
                    .build();
        }

        if (total < expectedWorkers || healthy < expectedWorkers || starting > 0 || staleStarting > 0 || stalled > 0) {
            String reason;
            if (inStartupGrace && (total < expectedWorkers || starting > 0)) {
                reason = "Workers partially started during startup grace period";
            } else if (staleStarting > 0) {
                reason = "One or more workers stuck in STARTING state";
            } else if (stalled > 0) {
                reason = "One or more workers missed heartbeat";
            } else {
                reason = "Fewer healthy workers than configured (" + healthy + "/" + expectedWorkers + ")";
            }
            return Health.status(DEGRADED)
                    .withDetail("enabled", true)
                    .withDetail("running", true)
                    .withDetail("expectedWorkers", expectedWorkers)
                    .withDetail("totalWorkers", total)
                    .withDetail("healthyWorkers", healthy)
                    .withDetail("startingWorkers", starting)
                    .withDetail("staleStartingWorkers", staleStarting)
                    .withDetail("stalledWorkers", stalled)
                    .withDetail("startupGrace", inStartupGrace)
                    .withDetail("reason", reason)
                    .build();
        }

        return Health.up()
                .withDetail("enabled", true)
                .withDetail("running", true)
                .withDetail("expectedWorkers", expectedWorkers)
                .withDetail("totalWorkers", total)
                .withDetail("healthyWorkers", healthy)
                .build();
    }

    public Health evaluateLeaseBacklog() {
        try {
            Map<String, Object> row = jdbc.queryForMap("""
                    SELECT count(*) AS expired_count,
                           COALESCE(FLOOR(EXTRACT(EPOCH FROM (now() - MIN(lease_expires_at)))), 0)::bigint AS oldest_expired_seconds
                      FROM events
                     WHERE status = 'PROCESSING' AND lease_expires_at < now()""");
            long expiredCount = ((Number) row.get("expired_count")).longValue();
            long oldestSeconds = Math.max(0L, ((Number) row.get("oldest_expired_seconds")).longValue());
            long downAgeThreshold = Math.max(60L, props.worker().leaseSeconds() * 4L);

            if (expiredCount == 0) {
                return Health.up()
                        .withDetail("expiredLeases", 0L)
                        .withDetail("oldestExpiredSeconds", 0L)
                        .build();
            }
            if (expiredCount >= DOWN_EXPIRED_COUNT_THRESHOLD || oldestSeconds >= downAgeThreshold) {
                return Health.down()
                        .withDetail("expiredLeases", expiredCount)
                        .withDetail("oldestExpiredSeconds", oldestSeconds)
                        .withDetail("reason", "Expired processing lease backlog exceeded threshold")
                        .build();
            }
            return Health.status(DEGRADED)
                    .withDetail("expiredLeases", expiredCount)
                    .withDetail("oldestExpiredSeconds", oldestSeconds)
                    .withDetail("reason", "Expired leases awaiting scheduled recovery")
                    .build();
        } catch (DataAccessException ex) {
            return Health.down()
                    .withDetail("reason", "Database unavailable while inspecting lease backlog")
                    .build();
        }
    }

    public Health evaluateWebhookCrypto() {
        try {
            List<Map<String, Object>> enabledRows = jdbc.queryForList("""
                    SELECT signing_secret_enc, previous_secret_enc, previous_secret_expires_at
                      FROM destinations
                     WHERE mode = 'WEBHOOK' AND enabled = TRUE""");
            long enabledCount = enabledRows.size();
            boolean masterKeyReady = cipher.isConfigured();

            if (enabledCount > 0 && !masterKeyReady) {
                return Health.down()
                        .withDetail("enabledWebhookDestinations", enabledCount)
                        .withDetail("masterKeyConfigured", false)
                        .withDetail("reason", "PULSEPIPE_WEBHOOK_MASTER_KEY is missing or invalid while WEBHOOK destinations are enabled")
                        .build();
            }
            if (enabledCount > 0) {
                Instant now = Instant.now();
                long missingCount = 0L;
                long unreadableCount = 0L;
                for (Map<String, Object> row : enabledRows) {
                    String enc = row.get("signing_secret_enc") instanceof String s ? s : null;
                    if (enc == null || enc.isBlank()) {
                        missingCount++;
                        continue;
                    }
                    boolean primaryOk = cipher.canDecrypt(enc);
                    boolean activePrevOk = true;
                    Object prevObj = row.get("previous_secret_enc");
                    Object expObj = row.get("previous_secret_expires_at");
                    if (prevObj instanceof String prev && !prev.isBlank() && expObj != null) {
                        Instant exp = expObj instanceof Timestamp ts ? ts.toInstant()
                                : expObj instanceof Instant ins ? ins : null;
                        if (exp != null && now.isBefore(exp)) {
                            activePrevOk = cipher.canDecrypt(prev);
                        }
                    }
                    if (!primaryOk || !activePrevOk) {
                        unreadableCount++;
                    }
                }
                if (unreadableCount > 0) {
                    return Health.down()
                            .withDetail("enabledWebhookDestinations", enabledCount)
                            .withDetail("masterKeyConfigured", true)
                            .withDetail("unreadableSigningSecrets", unreadableCount)
                            .withDetail("reason", "Configured master key failed to decrypt stored signing secret(s) for enabled WEBHOOK destination(s)")
                            .build();
                }
                if (missingCount > 0) {
                    return Health.status(DEGRADED)
                            .withDetail("enabledWebhookDestinations", enabledCount)
                            .withDetail("masterKeyConfigured", true)
                            .withDetail("missingSigningSecrets", missingCount)
                            .withDetail("reason", "One or more enabled WEBHOOK destinations lack an encrypted signing secret")
                            .build();
                }
            }
            return Health.up()
                    .withDetail("enabledWebhookDestinations", enabledCount)
                    .withDetail("masterKeyConfigured", masterKeyReady)
                    .withDetail("secretsVerified", enabledCount > 0)
                    .build();
        } catch (DataAccessException ex) {
            return Health.down()
                    .withDetail("reason", "Database unavailable while checking webhook cryptographic readiness")
                    .build();
        }
    }
}
