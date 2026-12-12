package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.PulsePipeApplication;
import com.pulsepipe.circuitbreaker.CircuitBreakerService;
import com.pulsepipe.circuitbreaker.CircuitPermit;
import com.pulsepipe.dto.DestinationDtos;
import com.pulsepipe.dto.RecoveryDtos;
import com.pulsepipe.entity.AttemptType;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.integration.webhook.WebhookSecretCipher;
import com.pulsepipe.repository.EventStateRepository;
import com.pulsepipe.scheduler.LeaseRecoveryScheduler;
import com.pulsepipe.security.AuthPrincipal;
import com.pulsepipe.service.ApprovalService;
import com.pulsepipe.service.DestinationService;
import com.pulsepipe.service.ReplayService;
import com.pulsepipe.worker.ClaimedEvent;
import com.pulsepipe.worker.EventProcessor;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Verifies multi-instance coordination against shared PostgreSQL state: concurrent job claiming,
 * strict lease renewal & crash recovery, HALF_OPEN probe reconciliation, serialized DLQ single/bulk
 * replay, concurrent destination/secret mutations, and at-least-once concurrent webhook delivery.
 */
@TestPropertySource(properties = {
        "pulsepipe.webhook.allow-local-targets=true",
        // Test-only 32-byte key (Base64 of "0123456789abcdef0123456789abcdef")
        "pulsepipe.webhook.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MultiInstanceReliabilityIntegrationTest extends AbstractIntegrationTest {

    @Autowired EventStateRepository state;
    @Autowired CircuitBreakerService circuit;
    @Autowired LeaseRecoveryScheduler leaseRecovery;
    @Autowired ReplayService replayService;
    @Autowired ApprovalService approvalService;
    @Autowired DestinationService destinationService;
    @Autowired WebhookSecretCipher cipher;
    @Autowired EventProcessor processor;

    private final List<HttpServer> servers = new ArrayList<>();
    private final List<ExecutorService> serverPools = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        for (HttpServer s : servers) {
            s.stop(0);
        }
        servers.clear();
        for (ExecutorService p : serverPools) {
            p.shutdownNow();
        }
        serverPools.clear();
        if (!workerPool.isRunning()) {
            workerPool.start();
        }
        jdbc.update("DELETE FROM destinations WHERE code NOT IN ('orders-service','payments-gateway','inventory-service','notifications-service','logistics-service')");
        jdbc.update("DELETE FROM circuit_breaker_states WHERE destination NOT IN ('orders-service','payments-gateway','inventory-service','notifications-service','logistics-service')");
        destinationRegistry.refresh();
    }

    private record DeliveredWebhook(String idempotencyKey, String attemptHeader, byte[] body) {
    }

    private record Receiver(HttpServer server, String url, List<DeliveredWebhook> requests) {
    }

    private Receiver startReceiver(Function<Headers, Integer> statusFn) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService pool = Executors.newCachedThreadPool();
        server.setExecutor(pool);
        serverPools.add(pool);
        List<DeliveredWebhook> received = new CopyOnWriteArrayList<>();
        server.createContext("/webhook", exchange -> handleExchange(exchange, received, statusFn));
        server.start();
        servers.add(server);
        return new Receiver(server, "http://127.0.0.1:" + server.getAddress().getPort() + "/webhook", received);
    }

    private static void handleExchange(HttpExchange exchange, List<DeliveredWebhook> received,
                                       Function<Headers, Integer> statusFn) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        Headers headers = exchange.getRequestHeaders();
        received.add(new DeliveredWebhook(
                headers.getFirst("Idempotency-Key"),
                headers.getFirst("X-PulsePipe-Delivery-Attempt"),
                body));
        int status = statusFn.apply(headers);
        byte[] resp = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, resp.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(resp);
        }
    }

    private void configureWebhook(String destination, String url, String plaintextSecret) {
        jdbc.update("""
                UPDATE destinations
                   SET mode = 'WEBHOOK', endpoint_url = ?, timeout_ms = 2000, enabled = TRUE,
                       signing_secret_enc = ?, secret_prefix = 'test', updated_at = now()
                 WHERE code = ?""", url, cipher.encrypt(plaintextSecret), destination);
    }

    private static void runAsAdmin(String username) {
        AuthPrincipal principal = new AuthPrincipal(username, "ADMIN", "default", AuthPrincipal.Kind.USER);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(principal, null, List.of()));
    }

    @Test
    @DisplayName("Two running application instances share webhook queue cleanly with zero duplicate claims")
    void twoInstancesDeliverWebhooksConcurrentlyWithoutDuplicateClaims() throws Exception {
        Receiver receiver = startReceiver(h -> 200);
        configureWebhook("orders-service", receiver.url(), "whsec_multi_inst_1");

        workerPool.stop();
        List<UUID> submitted = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            submitted.add(submit("ORDER_CREATED", order()));
        }

        // Start a second full Spring Boot instance pointing at the identical PostgreSQL database.
        try (ConfigurableApplicationContext instanceB = new SpringApplicationBuilder(PulsePipeApplication.class)
                .profiles("test")
                .run("--server.port=0",
                        "--spring.datasource.url=" + jdbcUrl(),
                        "--spring.datasource.username=" + dbUser(),
                        "--spring.datasource.password=" + dbPassword(),
                        "--spring.jmx.enabled=false",
                        "--pulsepipe.webhook.allow-local-targets=true",
                        "--pulsepipe.webhook.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")) {
            workerPool.start();
            await().atMost(Duration.ofSeconds(30)).until(() ->
                    jdbc.queryForObject("SELECT count(*) FROM events WHERE status = 'PROCESSED'", Integer.class) == 40);
        }

        assertThat(receiver.requests()).hasSize(40);
        Set<String> deliveredKeys = new HashSet<>();
        for (DeliveredWebhook w : receiver.requests()) {
            deliveredKeys.add(w.idempotencyKey());
        }
        assertThat(deliveredKeys).hasSize(40);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_attempts", Integer.class)).isEqualTo(40);
        // Both instances contributed distinct worker prefixes across the shared PostgreSQL queue.
        Integer distinctWorkers = jdbc.queryForObject("SELECT count(DISTINCT worker_id) FROM event_attempts", Integer.class);
        assertThat(distinctWorkers).isGreaterThan(1);
    }

    @Test
    @DisplayName("Expired leases reject late renewals, ignore batch renewals on reclaimed jobs, and recover safely")
    void strictLeaseRenewalAndCrashRecovery() throws Exception {
        workerPool.stop();

        UUID idExpired = submit("ORDER_CREATED", order());
        UUID idHealthy = submit("ORDER_CREATED", order());

        ClaimedEvent expiredJob = state.claim("crashed-instance-w1", 1, 60).get(0);
        ClaimedEvent healthyJob = state.claim("healthy-instance-w2", 1, 60).get(0);
        assertThat(expiredJob.eventId()).isNotEqualTo(healthyJob.eventId());

        // Deterministically expire expiredJob's lease without racing the scheduled recovery thread
        jdbc.update("UPDATE events SET lease_expires_at = now() - interval '2 seconds' WHERE id = ?", expiredJob.id());

        // Late single & batch lease renewals MUST be rejected once expired
        assertThat(state.renewLease(expiredJob.id(), "crashed-instance-w1", 30)).isFalse();
        assertThat(state.renewBatchLeases(List.of(expiredJob.id()), "crashed-instance-w1", 30)).isZero();

        // Batch renewal on healthyJob alongside a row reclaimed/owned by another worker only updates healthyJob
        jdbc.update("UPDATE events SET locked_by = 'other-instance-w9', lease_expires_at = now() + interval '60 seconds' WHERE id = ?",
                expiredJob.id());
        assertThat(state.renewBatchLeases(List.of(expiredJob.id(), healthyJob.id()), "healthy-instance-w2", 60))
                .isEqualTo(1);

        // Restore expired state for recovery verification (handles either direct recover() or background tick)
        jdbc.update("UPDATE events SET status = 'PROCESSING', locked_by = 'crashed-instance-w1', lease_expires_at = now() - interval '2 seconds' WHERE id = ?",
                expiredJob.id());
        leaseRecovery.recover();
        await().atMost(Duration.ofSeconds(5)).until(() -> "PENDING".equals(status(expiredJob.eventId())));
        assertThat(state.markProcessed(expiredJob.id(), "crashed-instance-w1")).isFalse();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_attempts WHERE event_id = ? AND outcome = 'LEASE_EXPIRED'",
                Integer.class, expiredJob.id())).isEqualTo(1);

        // Healthy job still owns its refreshed lease and completes cleanly via EventProcessor
        assertThat(processor.process(healthyJob, "healthy-instance-w2")).isEqualTo(EventProcessor.Result.PROCESSED);

        // Surviving worker pool finishes recovered expired job cleanly
        workerPool.start();
        awaitStatus(idExpired, "PROCESSED");
        awaitStatus(idHealthy, "PROCESSED");
    }

    @Test
    @DisplayName("HALF_OPEN probes coordinate atomically across instances and reconcile leaked vs active leases")
    void halfOpenProbeAcquisitionRecoveryAndReconciliation() throws Exception {
        workerPool.stop();
        jdbc.update("""
                UPDATE circuit_breaker_states
                   SET state = 'HALF_OPEN', half_open_in_flight = 0, half_open_successes = 0,
                       opened_at = now() - interval '20 seconds', last_transition_at = now()
                 WHERE destination = 'payments-gateway'""");

        // Submit 5 events, verify HALF_OPEN claim cap limits batch claim to max-calls (2), not all 5
        for (int i = 0; i < 5; i++) {
            submit("PAYMENT_COMPLETED", payment(null, null));
        }
        List<ClaimedEvent> claimed = state.claim("w-inst-a", 10, 60, 2);
        assertThat(claimed).hasSize(2);

        ClaimedEvent crashedProbe = claimed.get(0);
        ClaimedEvent liveProbe = claimed.get(1);

        // Give crashedProbe a 60s lease initially via acquireForEvent, then expire it deterministically
        CircuitPermit p1 = circuit.acquireForEvent("payments-gateway", crashedProbe.id(), "w-inst-a", 60);
        CircuitPermit p2 = circuit.acquireForEvent("payments-gateway", liveProbe.id(), "w-inst-a", 60);
        assertThat(p1.allowed()).isTrue();
        assertThat(p1.probe()).isTrue();
        assertThat(p2.allowed()).isTrue();
        assertThat(p2.probe()).isTrue();
        assertThat(jdbc.queryForObject("SELECT half_open_in_flight FROM circuit_breaker_states WHERE destination = 'payments-gateway'", Integer.class))
                .isEqualTo(2);

        // Expire crashedProbe while liveProbe stays active, and trigger maintain() stale reconciliation:
        // liveProbe (lease_expires_at > now()) MUST NOT be clobbered while crashedProbe's slot is reclaimed!
        jdbc.update("UPDATE events SET lease_expires_at = now() - interval '2 seconds' WHERE id = ?", crashedProbe.id());
        jdbc.update("UPDATE circuit_breaker_states SET last_transition_at = now() - interval '120 seconds' WHERE destination = 'payments-gateway'");
        circuit.maintain();
        assertThat(jdbc.queryForObject("SELECT half_open_in_flight FROM circuit_breaker_states WHERE destination = 'payments-gateway'", Integer.class))
                .isEqualTo(1);

        // Wait until crashedProbe is also cleared cleanly if background recovery didn't already run,
        // then test LeaseRecoveryScheduler releasing a fresh crashed probe slot immediately before maintain() runs.
        await().atMost(Duration.ofSeconds(5)).until(() ->
                !"PROCESSING".equals(jdbc.queryForObject("SELECT status FROM events WHERE id = ?", String.class, crashedProbe.id())));
        jdbc.update("UPDATE events SET status = 'PROCESSED', locked_by = NULL, circuit_probe = FALSE WHERE id = ?", crashedProbe.id());

        // Claim one fresh event for the 2nd probe slot while liveProbe remains active in slot 1
        List<ClaimedEvent> secondBatch = state.claim("w-inst-b", 1, 60, 2);
        assertThat(secondBatch).hasSize(1);
        ClaimedEvent crashedProbe2 = secondBatch.get(0);
        jdbc.update("UPDATE circuit_breaker_states SET last_transition_at = now() WHERE destination = 'payments-gateway'");
        assertThat(circuit.acquireForEvent("payments-gateway", crashedProbe2.id(), "w-inst-b", 60).probe()).isTrue();
        assertThat(jdbc.queryForObject("SELECT half_open_in_flight FROM circuit_breaker_states WHERE destination = 'payments-gateway'", Integer.class))
                .isEqualTo(2);

        // Crash w-inst-b and trigger LeaseRecoveryScheduler directly: half_open_in_flight drops back to 1 immediately!
        jdbc.update("UPDATE events SET lease_expires_at = now() - interval '2 seconds' WHERE id = ?", crashedProbe2.id());
        leaseRecovery.recover();
        await().atMost(Duration.ofSeconds(5)).until(() -> "PENDING".equals(status(crashedProbe2.eventId())));
        assertThat(jdbc.queryForObject("SELECT circuit_probe FROM events WHERE id = ?", Boolean.class, crashedProbe2.id())).isFalse();
        assertThat(jdbc.queryForObject("SELECT half_open_in_flight FROM circuit_breaker_states WHERE destination = 'payments-gateway'", Integer.class))
                .isEqualTo(1);
    }

    @Test
    @DisplayName("Concurrent DLQ single replay, bulk replay, mixed race, and approval expiry serialize without duplicates")
    void concurrentDlqReplayAndApprovalExpiry() throws Exception {
        // 1. Exhaust one event into DEAD_LETTER and test 12 concurrent single replays
        UUID dlqId1 = submit("PAYMENT_COMPLETED", payment("OUTAGE", null));
        awaitStatus(dlqId1, "DEAD_LETTER");
        workerPool.stop();

        ExecutorService pool = Executors.newFixedThreadPool(12);
        CountDownLatch latch1 = new CountDownLatch(1);
        List<Future<Boolean>> replayResults = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            final int idx = i;
            replayResults.add(pool.submit(() -> {
                latch1.await();
                runAsAdmin("op-" + idx);
                try {
                    replayService.retryOne(dlqId1, "concurrent single replay", true);
                    return true;
                } catch (ApiException ex) {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    return false;
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }));
        }
        latch1.countDown();
        int wins = 0;
        for (var f : replayResults) {
            if (f.get(30, TimeUnit.SECONDS)) wins++;
        }
        assertThat(wins).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT replay_count FROM events WHERE event_id = ?", Integer.class, dlqId1))
                .isEqualTo(1);

        // 2. Concurrent bulk replay requests for the same event only create ONE pending approval
        workerPool.start();
        UUID dlqId2 = submit("PAYMENT_COMPLETED", payment("OUTAGE", null));
        awaitStatus(dlqId2, "DEAD_LETTER");
        workerPool.stop();

        CountDownLatch latch2 = new CountDownLatch(1);
        List<Future<Boolean>> bulkResults = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            final int idx = i;
            bulkResults.add(pool.submit(() -> {
                latch2.await();
                runAsAdmin("bulk-op-" + idx);
                try {
                    replayService.requestBulkReplay(new RecoveryDtos.BulkReplayRequest(
                            List.of(dlqId2), null, null, null, null, "concurrent bulk"));
                    return true;
                } catch (ApiException ex) {
                    assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    return false;
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }));
        }
        latch2.countDown();
        int bulkWins = 0;
        for (var f : bulkResults) {
            if (f.get(30, TimeUnit.SECONDS)) bulkWins++;
        }
        assertThat(bulkWins).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recovery_approvals WHERE decision IS NULL", Integer.class))
                .isEqualTo(1);

        // 3. Concurrent mixed single vs bulk replay cannot both succeed on the same DEAD_LETTER event
        workerPool.start();
        UUID dlqId3 = submit("PAYMENT_COMPLETED", payment("OUTAGE", null));
        awaitStatus(dlqId3, "DEAD_LETTER");
        workerPool.stop();

        CountDownLatch latch3 = new CountDownLatch(1);
        List<Future<String>> mixedResults = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            mixedResults.add(pool.submit(() -> {
                latch3.await();
                runAsAdmin("single-" + idx);
                try {
                    replayService.retryOne(dlqId3, "race single", true);
                    return "SINGLE_OK";
                } catch (ApiException ex) {
                    return "CONFLICT";
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }));
            mixedResults.add(pool.submit(() -> {
                latch3.await();
                runAsAdmin("bulk-" + idx);
                try {
                    replayService.requestBulkReplay(new RecoveryDtos.BulkReplayRequest(
                            List.of(dlqId3), null, null, null, null, "race bulk"));
                    return "BULK_OK";
                } catch (ApiException ex) {
                    return "CONFLICT";
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }));
        }
        latch3.countDown();
        int singleWins = 0, mixedBulkWins = 0;
        for (var f : mixedResults) {
            String outcome = f.get(30, TimeUnit.SECONDS);
            if ("SINGLE_OK".equals(outcome)) singleWins++;
            if ("BULK_OK".equals(outcome)) mixedBulkWins++;
        }
        assertThat(singleWins + mixedBulkWins).isEqualTo(1);

        // 4. Concurrent expireOverdue across instances expires the pending bulk approval exactly once
        jdbc.update("UPDATE recovery_approvals SET expires_at = now() - interval '5 seconds' WHERE decision IS NULL");
        CountDownLatch latch4 = new CountDownLatch(1);
        List<Future<Integer>> expiryCounts = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            expiryCounts.add(pool.submit(() -> {
                latch4.await();
                return approvalService.expireOverdue();
            }));
        }
        latch4.countDown();
        int totalExpired = 0;
        for (var f : expiryCounts) {
            totalExpired += f.get(30, TimeUnit.SECONDS);
        }
        pool.shutdown();
        int expectedPendingApprovals = 1 + mixedBulkWins;
        assertThat(totalExpired).isEqualTo(expectedPendingApprovals);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action = 'APPROVAL_EXPIRED'", Integer.class))
                .isEqualTo(expectedPendingApprovals);
    }

    @Test
    @DisplayName("Concurrent destination updates and secret rotations serialize cleanly without lost secrets")
    void concurrentDestinationUpdatesAndRotationsSerializeCleanly() throws Exception {
        runAsAdmin("admin");
        var created = destinationService.create(new DestinationDtos.CreateDestinationRequest(
                "concurrent-hook", "Concurrent Hook", DestinationMode.WEBHOOK,
                "http://127.0.0.1:9999/hook", 3000, Map.of("X-Tag", "init"), true));
        SecurityContextHolder.clearContext();
        assertThat(created.signingSecret()).startsWith("whsec_");

        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<String>> rotatedSecrets = new ArrayList<>();
        List<Future<Boolean>> updates = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            final int idx = i;
            rotatedSecrets.add(pool.submit(() -> {
                start.await();
                runAsAdmin("rotator-" + idx);
                try {
                    return destinationService.rotateSecret("concurrent-hook").signingSecret();
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }));
            updates.add(pool.submit(() -> {
                start.await();
                runAsAdmin("updater-" + idx);
                try {
                    destinationService.update("concurrent-hook", new DestinationDtos.UpdateDestinationRequest(
                            "Concurrent Hook", DestinationMode.WEBHOOK, "http://127.0.0.1:9999/hook",
                            3000 + idx * 100, Map.of("X-Tag", "u" + idx), true));
                    return true;
                } finally {
                    SecurityContextHolder.clearContext();
                }
            }));
        }
        start.countDown();
        List<String> allRotated = new ArrayList<>();
        for (var f : rotatedSecrets) {
            allRotated.add(f.get(30, TimeUnit.SECONDS));
        }
        for (var f : updates) {
            assertThat(f.get(30, TimeUnit.SECONDS)).isTrue();
        }
        pool.shutdown();

        // Final encrypted secret in DB decrypts cleanly and belongs to one of the issued rotations (no overwrite back to initial secret!).
        String finalEnc = jdbc.queryForObject("SELECT signing_secret_enc FROM destinations WHERE code = 'concurrent-hook'", String.class);
        String finalPlain = cipher.decrypt(finalEnc);
        assertThat(allRotated).contains(finalPlain);
        assertThat(finalPlain).isNotEqualTo(created.signingSecret());
        Long version = jdbc.queryForObject("SELECT version FROM destinations WHERE code = 'concurrent-hook'", Long.class);
        assertThat(version).isGreaterThanOrEqualTo(10L);
    }

    @Test
    @DisplayName("At-least-once concurrent webhook retries preserve Idempotency-Key across attempts")
    void concurrentWebhookRetriesPreserveIdempotencyKey() throws Exception {
        Receiver receiver = startReceiver(h -> "1".equals(h.getFirst("X-PulsePipe-Delivery-Attempt")) ? 503 : 200);
        configureWebhook("payments-gateway", receiver.url(), "whsec_retry_concurrent");

        workerPool.stop();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            ids.add(submit("PAYMENT_COMPLETED", payment(null, null)));
        }

        try (ConfigurableApplicationContext instanceB = new SpringApplicationBuilder(PulsePipeApplication.class)
                .profiles("test")
                .run("--server.port=0",
                        "--spring.datasource.url=" + jdbcUrl(),
                        "--spring.datasource.username=" + dbUser(),
                        "--spring.datasource.password=" + dbPassword(),
                        "--spring.jmx.enabled=false",
                        "--pulsepipe.webhook.allow-local-targets=true",
                        "--pulsepipe.webhook.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")) {
            workerPool.start();
            await().atMost(Duration.ofSeconds(30)).until(() ->
                    jdbc.queryForObject("SELECT count(*) FROM events WHERE status = 'PROCESSED'", Integer.class) == 8);
        }

        // At-least-once: each event tried attempt 1 (503) and succeeded on attempt 2 (200) with identical Idempotency-Key.
        assertThat(receiver.requests()).hasSize(16);
        Map<String, List<String>> attemptsByKey = new HashMap<>();
        for (DeliveredWebhook req : receiver.requests()) {
            attemptsByKey.computeIfAbsent(req.idempotencyKey(), k -> new ArrayList<>()).add(req.attemptHeader());
        }
        assertThat(attemptsByKey).hasSize(8);
        for (UUID id : ids) {
            assertThat(attemptsByKey.get(id.toString())).containsExactlyInAnyOrder("1", "2");
        }
    }
}
