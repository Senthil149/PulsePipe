package com.pulsepipe.unit;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.CircuitState;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.integration.webhook.WebhookSecretCipher;
import com.pulsepipe.monitoring.LeaseBacklogHealthIndicator;
import com.pulsepipe.monitoring.MonitoringHealthService;
import com.pulsepipe.monitoring.PulsePipeMetrics;
import com.pulsepipe.monitoring.WebhookCryptoHealthIndicator;
import com.pulsepipe.monitoring.WorkerPoolHealthIndicator;
import com.pulsepipe.security.RequestGuardFilter;
import com.pulsepipe.worker.DeliveryExecutor;
import com.pulsepipe.worker.WorkerPool;
import com.pulsepipe.worker.WorkerRegistry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PulsePipeMetricsAndHealthUnitTest {

    @Test
    void recordsCountersTimersAndBoundedTagsWithoutHighCardinalityLabels() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        WorkerRegistry workers = new WorkerRegistry();
        var w = workers.register("worker-abcd1234-1");
        w.heartbeat("IDLE", null);

        PulsePipeProperties props = new PulsePipeProperties(
                null,
                new PulsePipeProperties.Worker(true, 2, 10, 250, 30, 1500, 5000),
                null, null, null, null, null, null, null,
                new PulsePipeProperties.Webhook(null, 5000, 4096, 24, false));
        DeliveryExecutor executor = new DeliveryExecutor(props);
        try {
            PulsePipeMetrics metrics = new PulsePipeMetrics(null, workers, executor);
            metrics.bindTo(registry);

            metrics.recordIngestion("accepted");
            metrics.recordIngestion("duplicate");
            metrics.recordRateLimitRejected("events");
            metrics.recordDelivery("orders-service", DestinationMode.WEBHOOK, "success", Duration.ofMillis(45));
            metrics.recordDelivery("orders-service", DestinationMode.WEBHOOK, "transient_failure", Duration.ofMillis(120));
            metrics.recordWebhookHttpResponse("orders-service", "2xx");
            metrics.recordWebhookHttpResponse("orders-service", "5xx");
            metrics.recordRetryScheduled("orders-service");
            metrics.recordDlqEntered("orders-service", EventStatus.DEAD_LETTER);
            metrics.recordLeaseExpired("orders-service");
            metrics.recordCircuitTransition("orders-service", CircuitState.CLOSED, CircuitState.OPEN);
            metrics.recordCircuitProbe("orders-service", "success");

            assertThat(registry.get("pulsepipe.events.ingested").tag("outcome", "accepted").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.events.ingested").tag("outcome", "duplicate").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.rate.limit.rejected").tag("endpoint", "events").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.deliveries")
                    .tag("destination", "orders-service").tag("mode", "WEBHOOK").tag("outcome", "success").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.delivery.duration")
                    .tag("destination", "orders-service").tag("mode", "WEBHOOK").timer().count()).isEqualTo(2L);
            assertThat(registry.get("pulsepipe.webhook.http.responses").tag("status_class", "5xx").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.retries.scheduled").tag("destination", "orders-service").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.dlq.entered").tag("status", "DEAD_LETTER").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.leases.expired").tag("destination", "orders-service").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.circuit.transitions")
                    .tag("from", "CLOSED").tag("to", "OPEN").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.circuit.probes").tag("outcome", "success").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.workers.active").gauge().value()).isEqualTo(1.0);
            assertThat(registry.get("pulsepipe.workers.healthy").gauge().value()).isEqualTo(1.0);

            // Strict cardinality & privacy invariant: never expose eventId, workerId, url, secret, or payload in meter tags
            for (Meter meter : registry.getMeters()) {
                for (var tag : meter.getId().getTags()) {
                    assertThat(tag.getKey()).isNotIn("eventId", "workerId", "url", "endpointUrl", "secret", "payload");
                    assertThat(tag.getValue()).doesNotContain("worker-abcd1234-1");
                }
            }
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void evaluatesWorkerPoolUpDegradedAndDownStates() {
        PulsePipeProperties enabledProps = new PulsePipeProperties(
                null, new PulsePipeProperties.Worker(true, 2, 10, 250, 30, 1500, 5000),
                null, null, null, null, null, null, null);
        WorkerPool pool = mock(WorkerPool.class);
        WorkerRegistry registry = mock(WorkerRegistry.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        WebhookSecretCipher cipher = mock(WebhookSecretCipher.class);

        MonitoringHealthService svc = new MonitoringHealthService(enabledProps, pool, registry, jdbc, cipher);
        WorkerPoolHealthIndicator indicator = new WorkerPoolHealthIndicator(svc);

        when(pool.isRunning()).thenReturn(true);
        when(pool.getStartedAt()).thenReturn(Instant.now().minusSeconds(30));
        when(registry.snapshot()).thenReturn(List.of(
                new WorkerRegistry.WorkerSnapshot("w1", "IDLE", Instant.now(), 1, 0, null, true),
                new WorkerRegistry.WorkerSnapshot("w2", "PROCESSING", Instant.now(), 2, 0, "e1", true)));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.UP);

        when(registry.snapshot()).thenReturn(List.of(
                new WorkerRegistry.WorkerSnapshot("w1", "IDLE", Instant.now(), 1, 0, null, true),
                new WorkerRegistry.WorkerSnapshot("w2", "PROCESSING", Instant.now().minusSeconds(60), 2, 0, "e1", false)));
        assertThat(indicator.health().getStatus()).isEqualTo(MonitoringHealthService.DEGRADED);

        // Zero workers: DEGRADED within startup grace, DOWN once grace expires or startedAt is absent
        when(pool.getStartedAt()).thenReturn(Instant.now().minusSeconds(2));
        when(registry.snapshot()).thenReturn(List.of());
        var zeroGrace = indicator.health();
        assertThat(zeroGrace.getStatus()).isEqualTo(MonitoringHealthService.DEGRADED);
        assertThat(zeroGrace.getDetails().get("startupGrace")).isEqualTo(true);

        when(pool.getStartedAt()).thenReturn(Instant.now().minusSeconds(30));
        var zeroExpired = indicator.health();
        assertThat(zeroExpired.getStatus()).isEqualTo(Status.DOWN);
        assertThat(zeroExpired.getDetails().get("reason").toString()).contains("No workers registered");

        // Partial worker registration (1 of 2 configured) is DEGRADED during and after startup grace
        when(pool.getStartedAt()).thenReturn(Instant.now().minusSeconds(2));
        when(registry.snapshot()).thenReturn(List.of(
                new WorkerRegistry.WorkerSnapshot("w1", "IDLE", Instant.now(), 1, 0, null, true)));
        var partialGrace = indicator.health();
        assertThat(partialGrace.getStatus()).isEqualTo(MonitoringHealthService.DEGRADED);
        assertThat(partialGrace.getDetails().get("startupGrace")).isEqualTo(true);

        when(pool.getStartedAt()).thenReturn(Instant.now().minusSeconds(30));
        var partialExpired = indicator.health();
        assertThat(partialExpired.getStatus()).isEqualTo(MonitoringHealthService.DEGRADED);
        assertThat(partialExpired.getDetails().get("startupGrace")).isEqualTo(false);

        // Fresh STARTING worker during grace -> DEGRADED; stale STARTING worker outside grace -> DOWN/DEGRADED (never UP)
        when(pool.getStartedAt()).thenReturn(Instant.now().minusSeconds(2));
        when(registry.snapshot()).thenReturn(List.of(
                new WorkerRegistry.WorkerSnapshot("w1", "STARTING", null, 0, 0, null, false),
                new WorkerRegistry.WorkerSnapshot("w2", "STARTING", null, 0, 0, null, false)));
        assertThat(indicator.health().getStatus()).isEqualTo(MonitoringHealthService.DEGRADED);

        when(pool.getStartedAt()).thenReturn(Instant.now().minusSeconds(30));
        when(registry.snapshot()).thenReturn(List.of(
                new WorkerRegistry.WorkerSnapshot("w1", "STARTING", Instant.now().minusSeconds(30), 0, 0, null, false)));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        when(registry.snapshot()).thenReturn(List.of(
                new WorkerRegistry.WorkerSnapshot("w1", "IDLE", Instant.now(), 1, 0, null, true),
                new WorkerRegistry.WorkerSnapshot("w2", "STARTING", Instant.now().minusSeconds(30), 0, 0, null, false)));
        assertThat(indicator.health().getStatus()).isEqualTo(MonitoringHealthService.DEGRADED);

        when(registry.snapshot()).thenReturn(List.of(
                new WorkerRegistry.WorkerSnapshot("w1", "IDLE", Instant.now().minusSeconds(60), 1, 0, null, false)));
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        when(pool.isRunning()).thenReturn(false);
        assertThat(indicator.health().getStatus()).isEqualTo(Status.DOWN);

        PulsePipeProperties disabledProps = new PulsePipeProperties(
                null, new PulsePipeProperties.Worker(false, 2, 10, 250, 30, 1500, 5000),
                null, null, null, null, null, null, null);
        assertThat(new MonitoringHealthService(disabledProps, pool, registry, jdbc, cipher).evaluateWorkerPool().getStatus())
                .isEqualTo(Status.UP);
    }

    @Test
    void evaluatesLeaseBacklogAndWebhookCryptoHealthConditions() {
        PulsePipeProperties props = new PulsePipeProperties(
                null, new PulsePipeProperties.Worker(true, 2, 10, 250, 30, 1500, 5000),
                null, null, null, null, null, null, null);
        WorkerPool pool = mock(WorkerPool.class);
        WorkerRegistry registry = mock(WorkerRegistry.class);
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        WebhookSecretCipher cipher = mock(WebhookSecretCipher.class);

        MonitoringHealthService svc = new MonitoringHealthService(props, pool, registry, jdbc, cipher);
        LeaseBacklogHealthIndicator leaseIndicator = new LeaseBacklogHealthIndicator(svc);
        WebhookCryptoHealthIndicator cryptoIndicator = new WebhookCryptoHealthIndicator(svc);

        // Lease backlog: UP -> DEGRADED -> DOWN -> DB failure DOWN
        when(jdbc.queryForMap(anyString())).thenReturn(Map.of("expired_count", 0L, "oldest_expired_seconds", 0L));
        assertThat(leaseIndicator.health().getStatus()).isEqualTo(Status.UP);

        when(jdbc.queryForMap(anyString())).thenReturn(Map.of("expired_count", 3L, "oldest_expired_seconds", 12L));
        assertThat(leaseIndicator.health().getStatus()).isEqualTo(MonitoringHealthService.DEGRADED);

        when(jdbc.queryForMap(anyString())).thenReturn(Map.of("expired_count", 60L, "oldest_expired_seconds", 10L));
        assertThat(leaseIndicator.health().getStatus()).isEqualTo(Status.DOWN);

        when(jdbc.queryForMap(anyString())).thenThrow(new DataAccessResourceFailureException("db down"));
        assertThat(leaseIndicator.health().getStatus()).isEqualTo(Status.DOWN);

        // Webhook crypto: UP (no enabled webhooks) -> DOWN (enabled webhooks, no master key) -> DEGRADED (missing secret) -> DOWN (wrong master key) -> UP
        when(jdbc.queryForList(anyString())).thenReturn(List.of());
        when(cipher.isConfigured()).thenReturn(false);
        assertThat(cryptoIndicator.health().getStatus()).isEqualTo(Status.UP);

        Map<String, Object> validRow = new HashMap<>();
        validRow.put("signing_secret_enc", "v1:iv:ct1");
        validRow.put("previous_secret_enc", null);
        validRow.put("previous_secret_expires_at", null);

        Map<String, Object> missingSecretRow = new HashMap<>();
        missingSecretRow.put("signing_secret_enc", "");
        missingSecretRow.put("previous_secret_enc", null);
        missingSecretRow.put("previous_secret_expires_at", null);

        when(jdbc.queryForList(anyString())).thenReturn(List.of(validRow));
        when(cipher.isConfigured()).thenReturn(false);
        assertThat(cryptoIndicator.health().getStatus()).isEqualTo(Status.DOWN);

        when(cipher.isConfigured()).thenReturn(true);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(validRow, missingSecretRow));
        when(cipher.canDecrypt("v1:iv:ct1")).thenReturn(true);
        assertThat(cryptoIndicator.health().getStatus()).isEqualTo(MonitoringHealthService.DEGRADED);

        // Wrong syntactically valid master key: canDecrypt fails -> DOWN, never falsely UP, no secret leaked
        when(jdbc.queryForList(anyString())).thenReturn(List.of(validRow));
        when(cipher.canDecrypt("v1:iv:ct1")).thenReturn(false);
        var mismatch = cryptoIndicator.health();
        assertThat(mismatch.getStatus()).isEqualTo(Status.DOWN);
        assertThat(mismatch.getDetails().get("unreadableSigningSecrets")).isEqualTo(1L);
        assertThat(mismatch.getDetails().toString()).doesNotContain("v1:iv:ct1");

        // Real cipher mismatch check with two distinct valid 32-byte Base64 keys
        String keyA = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());
        String keyB = Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes());
        String encWithA = new WebhookSecretCipher(keyA).encrypt("whsec_real_secret_value");
        WebhookSecretCipher wrongKeyCipher = new WebhookSecretCipher(keyB);
        Map<String, Object> realRow = Map.of("signing_secret_enc", encWithA);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(realRow));
        MonitoringHealthService realSvc = new MonitoringHealthService(props, pool, registry, jdbc, wrongKeyCipher);
        assertThat(realSvc.evaluateWebhookCrypto().getStatus()).isEqualTo(Status.DOWN);

        when(cipher.isConfigured()).thenReturn(true);
        when(cipher.canDecrypt("v1:iv:ct1")).thenReturn(true);
        when(jdbc.queryForList(anyString())).thenReturn(List.of(validRow));
        var okCrypto = cryptoIndicator.health();
        assertThat(okCrypto.getStatus()).isEqualTo(Status.UP);
        assertThat(okCrypto.getDetails().get("secretsVerified")).isEqualTo(true);
    }

    @Test
    void boundsDestinationCardinalityToConfiguredCap() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PulsePipeMetrics bounded = new PulsePipeMetrics(null, new WorkerRegistry(), null, 3);
        bounded.bindTo(registry);

        for (int i = 0; i < 20; i++) {
            bounded.recordDelivery("dest-" + i, DestinationMode.SIMULATED, "success", Duration.ofMillis(5));
            bounded.recordCircuitTransition("dest-" + i, CircuitState.CLOSED, CircuitState.OPEN);
        }

        Set<String> destinationTags = new HashSet<>();
        registry.find("pulsepipe.deliveries").counters()
                .forEach(c -> destinationTags.add(c.getId().getTag("destination")));

        assertThat(destinationTags).containsExactlyInAnyOrder("dest-0", "dest-1", "dest-2", "other");
        assertThat(registry.get("pulsepipe.deliveries").tag("destination", "other").counter().count()).isEqualTo(17.0);
        assertThat(registry.get("pulsepipe.circuit.transitions").tag("destination", "other").counter().count()).isEqualTo(17.0);
    }

    @Test
    void requestGuardFilterIncrementsRateLimitRejectedMetric() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        PulsePipeMetrics metrics = new PulsePipeMetrics(null, new WorkerRegistry(), null);
        metrics.bindTo(registry);

        PulsePipeProperties props = new PulsePipeProperties(
                null, null, null, null, null,
                new PulsePipeProperties.Ingestion(500, 65536, 4_194_304L),
                null,
                new PulsePipeProperties.RateLimit(true, 1, 1, 1),
                null,
                null);
        RequestGuardFilter filter = new RequestGuardFilter(props, metrics);

        MockHttpServletRequest e1 = new MockHttpServletRequest("POST", "/api/v1/events");
        MockHttpServletResponse r1 = new MockHttpServletResponse();
        filter.doFilter(e1, r1, new MockFilterChain());
        assertThat(r1.getStatus()).isEqualTo(200);

        MockHttpServletRequest e2 = new MockHttpServletRequest("POST", "/api/v1/events");
        MockHttpServletResponse r2 = new MockHttpServletResponse();
        filter.doFilter(e2, r2, new MockFilterChain());
        assertThat(r2.getStatus()).isEqualTo(429);

        MockHttpServletRequest l1 = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        l1.setRemoteAddr("10.0.0.5");
        MockHttpServletResponse lr1 = new MockHttpServletResponse();
        filter.doFilter(l1, lr1, new MockFilterChain());
        assertThat(lr1.getStatus()).isEqualTo(200);

        MockHttpServletRequest l2 = new MockHttpServletRequest("POST", "/api/v1/auth/login");
        l2.setRemoteAddr("10.0.0.5");
        MockHttpServletResponse lr2 = new MockHttpServletResponse();
        filter.doFilter(l2, lr2, new MockFilterChain());
        assertThat(lr2.getStatus()).isEqualTo(429);

        assertThat(registry.get("pulsepipe.rate.limit.rejected").tag("endpoint", "events").counter().count()).isEqualTo(1.0);
        assertThat(registry.get("pulsepipe.rate.limit.rejected").tag("endpoint", "login").counter().count()).isEqualTo(1.0);
    }

    @Test
    void refreshSnapshotIsAtomicObservableAndResilientToConcurrentOrPartialDbErrors() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        PulsePipeMetrics metrics = new PulsePipeMetrics(jdbc, new WorkerRegistry(), null);
        metrics.bindTo(registry);

        AtomicInteger cycle = new AtomicInteger(0);
        doAnswer(inv -> {
            RowCallbackHandler rch = inv.getArgument(1);
            String sql = inv.getArgument(0);
            int c = cycle.get();
            java.sql.ResultSet rs = mock(java.sql.ResultSet.class);
            when(rs.getString("status")).thenReturn("PENDING");
            when(rs.getString("state")).thenReturn("OPEN");
            if (sql.contains("FROM events")) {
                when(rs.getLong("n")).thenReturn(c == 0 ? 5L : 99L);
            } else {
                when(rs.getLong("n")).thenReturn(c == 0 ? 1L : 4L);
            }
            rch.processRow(rs);
            return null;
        }).when(jdbc).query(anyString(), any(RowCallbackHandler.class));

        when(jdbc.queryForObject(anyString(), eq(Long.class))).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            int c = cycle.get();
            if (c == 1 && sql.contains("lease_expires_at")) {
                throw new DataAccessResourceFailureException("transient failure mid-refresh");
            }
            return c == 0 ? (sql.contains("lease_expires_at") ? 2L : 10L) : 7L;
        });

        // Cycle 0 succeeds -> baseline snapshot published atomically
        metrics.refreshSnapshot();
        assertThat(registry.get("pulsepipe.events.queue.depth").tag("status", "PENDING").gauge().value()).isEqualTo(5.0);
        assertThat(registry.get("pulsepipe.events.oldest.pending.age.seconds").gauge().value()).isEqualTo(10.0);
        assertThat(registry.get("pulsepipe.leases.overdue").gauge().value()).isEqualTo(2.0);
        assertThat(registry.get("pulsepipe.circuits.open").gauge().value()).isEqualTo(1.0);
        double firstSuccessTs = registry.get("pulsepipe.metrics.snapshot.last.success.seconds").gauge().value();
        assertThat(firstSuccessTs).isGreaterThan(0.0);
        assertThat(registry.get("pulsepipe.metrics.snapshot.errors").counter().count()).isEqualTo(0.0);

        // Cycle 1 fails mid-refresh after queue query returned 99 -> old snapshot stays completely intact (no 99 leak)
        cycle.set(1);
        metrics.refreshSnapshot();
        assertThat(registry.get("pulsepipe.events.queue.depth").tag("status", "PENDING").gauge().value()).isEqualTo(5.0);
        assertThat(registry.get("pulsepipe.events.oldest.pending.age.seconds").gauge().value()).isEqualTo(10.0);
        assertThat(registry.get("pulsepipe.leases.overdue").gauge().value()).isEqualTo(2.0);
        assertThat(registry.get("pulsepipe.circuits.open").gauge().value()).isEqualTo(1.0);
        assertThat(registry.get("pulsepipe.metrics.snapshot.last.success.seconds").gauge().value()).isEqualTo(firstSuccessTs);
        assertThat(registry.get("pulsepipe.metrics.snapshot.errors").counter().count()).isEqualTo(1.0);

        // Concurrent refresh + gauge reads observe only consistent snapshot states
        cycle.set(2);
        var exec = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            final int id = i;
            futures.add(exec.submit(() -> {
                start.await();
                if (id % 2 == 0) {
                    metrics.refreshSnapshot();
                } else {
                    for (int k = 0; k < 25; k++) {
                        double pending = registry.get("pulsepipe.events.queue.depth").tag("status", "PENDING").gauge().value();
                        double overdue = registry.get("pulsepipe.leases.overdue").gauge().value();
                        assertThat(pending == 5.0 ? overdue == 2.0 : overdue == 7.0).isTrue();
                    }
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        exec.shutdown();
    }

    @Test
    void metricRecordingFailureNeverPropagatesToCallers() {
        PulsePipeMetrics brokenCounterMetrics = new PulsePipeMetrics(null, new WorkerRegistry(), null);
        SimpleMeterRegistry throwingFilterRegistry = new SimpleMeterRegistry();
        throwingFilterRegistry.config().meterFilter(new io.micrometer.core.instrument.config.MeterFilter() {
            @Override
            public io.micrometer.core.instrument.config.MeterFilterReply accept(Meter.Id id) {
                if (id.getName().equals("pulsepipe.events.ingested")) {
                    throw new IllegalStateException("simulated meter filter failure");
                }
                return io.micrometer.core.instrument.config.MeterFilterReply.NEUTRAL;
            }
        });
        brokenCounterMetrics.bindTo(throwingFilterRegistry);
        assertThatCode(() -> {
            brokenCounterMetrics.recordIngestion("accepted");
            brokenCounterMetrics.recordAfterCommit(() -> brokenCounterMetrics.recordIngestion("accepted"));
            brokenCounterMetrics.recordDelivery("orders-service", DestinationMode.SIMULATED, "success", Duration.ofMillis(10));
        }).doesNotThrowAnyException();
    }
}
