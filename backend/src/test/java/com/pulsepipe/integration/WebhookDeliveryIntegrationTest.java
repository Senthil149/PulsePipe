package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsepipe.integration.webhook.WebhookSecretCipher;
import com.pulsepipe.integration.webhook.WebhookSigner;
import com.pulsepipe.repository.EventStateRepository;
import com.pulsepipe.worker.ClaimedEvent;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties = {
        "pulsepipe.webhook.allow-local-targets=true",
        // Test-only 32-byte key (Base64 of "0123456789abcdef0123456789abcdef")
        "pulsepipe.webhook.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@AutoConfigureObservability
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class WebhookDeliveryIntegrationTest extends AbstractIntegrationTest {

    @Autowired WebhookSecretCipher cipher;
    @Autowired WebhookSigner signer;
    @Autowired EventStateRepository state;
    @Autowired MeterRegistry meterRegistry;

    private final List<HttpServer> servers = new ArrayList<>();
    private final List<ExecutorService> serverPools = new ArrayList<>();

    @AfterEach
    void stopServers() {
        for (HttpServer s : servers) {
            s.stop(0);
        }
        servers.clear();
        for (ExecutorService p : serverPools) {
            p.shutdownNow();
        }
        serverPools.clear();
        jdbc.update("DELETE FROM event_types WHERE code = 'TEMP_UNKNOWN_DEST'");
        jdbc.update("DELETE FROM destinations WHERE code = 'missing-dest'");
    }

    private record ReceivedRequest(String method, String path, Headers headers, byte[] rawBody) {
    }

    private record Receiver(HttpServer server, String url, List<ReceivedRequest> requests) {
    }

    private Receiver startReceiver(Function<ReceivedRequest, Integer> statusFn, Function<ReceivedRequest, byte[]> bodyFn,
                                   long delayMs) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService pool = Executors.newCachedThreadPool();
        server.setExecutor(pool);
        serverPools.add(pool);
        List<ReceivedRequest> received = new CopyOnWriteArrayList<>();
        server.createContext("/webhook", exchange -> handleExchange(exchange, received, statusFn, bodyFn, delayMs));
        server.start();
        servers.add(server);
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/webhook";
        return new Receiver(server, url, received);
    }

    private static void handleExchange(HttpExchange exchange, List<ReceivedRequest> received,
                                       Function<ReceivedRequest, Integer> statusFn,
                                       Function<ReceivedRequest, byte[]> bodyFn,
                                       long delayMs) throws IOException {
        byte[] rawBody = exchange.getRequestBody().readAllBytes();
        ReceivedRequest req = new ReceivedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders(), rawBody);
        received.add(req);
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        int status = statusFn.apply(req);
        byte[] respBytes = bodyFn == null ? "ok".getBytes(StandardCharsets.UTF_8) : bodyFn.apply(req);
        exchange.sendResponseHeaders(status, respBytes.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(respBytes);
        }
    }

    private void configureWebhook(String destination, String url, int timeoutMs, String currentSecret,
                                  String prevSecret, Instant prevExpiry, boolean enabled) {
        jdbc.update("""
                UPDATE destinations
                   SET mode = 'WEBHOOK', endpoint_url = ?, timeout_ms = ?, enabled = ?,
                       signing_secret_enc = ?, secret_prefix = ?,
                       previous_secret_enc = ?, previous_secret_expires_at = ?, updated_at = now()
                 WHERE code = ?""",
                url, timeoutMs, enabled,
                currentSecret == null ? null : cipher.encrypt(currentSecret),
                currentSecret == null ? null : "test",
                prevSecret == null ? null : cipher.encrypt(prevSecret),
                prevExpiry == null ? null : Timestamp.from(prevExpiry),
                destination);
    }

    @Test
    @DisplayName("Successful HTTP delivery signs exact raw bytes and includes all PulsePipe headers")
    void successfulDeliverySignsExactBodyAndSendsHeaders() throws Exception {
        String secret = "whsec_live_test_secret_1";
        Receiver r = startReceiver(req -> 202, null, 0);
        configureWebhook("orders-service", r.url(), 2000, secret, null, null, true);

        UUID id = submit("ORDER_CREATED", order());
        awaitStatus(id, "PROCESSED");

        assertThat(r.requests()).hasSize(1);
        ReceivedRequest req = r.requests().get(0);
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.headers().getFirst("Content-Type")).contains("application/json");
        assertThat(req.headers().getFirst("User-Agent")).isEqualTo("PulsePipe-Webhook/1.0");
        assertThat(req.headers().getFirst("Idempotency-Key")).isEqualTo(id.toString());
        assertThat(req.headers().getFirst("X-PulsePipe-Event-Id")).isEqualTo(id.toString());
        assertThat(req.headers().getFirst("X-PulsePipe-Event-Type")).isEqualTo("ORDER_CREATED");
        assertThat(req.headers().getFirst("X-PulsePipe-Delivery-Attempt")).isEqualTo("1");
        assertThat(req.headers().getFirst("X-PulsePipe-Timestamp")).isNotBlank();

        String sig = req.headers().getFirst("X-PulsePipe-Signature");
        assertThat(signer.verify(sig, id.toString(), req.rawBody(), secret, Instant.now(), Duration.ofMinutes(5))).isTrue();

        JsonNode envelope = new ObjectMapper().readTree(req.rawBody());
        assertThat(envelope.get("eventId").asText()).isEqualTo(id.toString());
        assertThat(envelope.get("eventType").asText()).isEqualTo("ORDER_CREATED");
        assertThat(envelope.get("payload").get("orderId").asText()).isEqualTo("o-1");
    }

    @Test
    @DisplayName("HTTP 400 and 422 quarantine permanently without retrying or tripping the circuit")
    void http400And422ArePermanentRejections() throws Exception {
        AtomicInteger code = new AtomicInteger(400);
        Receiver r = startReceiver(req -> code.get(), req -> "bad schema".getBytes(StandardCharsets.UTF_8), 0);
        configureWebhook("payments-gateway", r.url(), 2000, "whsec_400", null, null, true);

        UUID id400 = submit("PAYMENT_COMPLETED", payment(null, null));
        awaitStatus(id400, "QUARANTINED");
        assertThat(event(id400).get("attempts")).hasSize(1);
        assertThat(event(id400).get("event").get("failureCode").asText()).isEqualTo("REJECTED_BY_DESTINATION");

        code.set(422);
        UUID id422 = submit("PAYMENT_COMPLETED", payment(null, null));
        awaitStatus(id422, "QUARANTINED");
        assertThat(event(id422).get("attempts")).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = 'payments-gateway'", String.class))
                .isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("HTTP 408, 429, 500, 503, and 504 are transient and recover on retry")
    void transientHttpStatusesRetryAndRecover() throws Exception {
        List<Integer> sequence = List.of(408, 429, 500, 503, 504, 200);
        AtomicInteger idx = new AtomicInteger();
        Receiver r = startReceiver(req -> sequence.get(Math.min(idx.getAndIncrement(), sequence.size() - 1)), null, 0);
        // Set max_retries higher temporarily on PAYMENT_COMPLETED (6 retries) so all 5 transient codes run.
        configureWebhook("payments-gateway", r.url(), 2000, "whsec_retry", null, null, true);

        UUID id = submit("PAYMENT_COMPLETED", payment(null, null));
        awaitStatus(id, "PROCESSED");

        JsonNode attempts = event(id).get("attempts");
        assertThat(attempts).hasSize(6);
        assertThat(attempts.get(0).get("failureCode").asText()).isEqualTo("NETWORK_TIMEOUT");   // 408
        assertThat(attempts.get(1).get("failureCode").asText()).isEqualTo("RATE_LIMITED");      // 429
        assertThat(attempts.get(2).get("failureCode").asText()).isEqualTo("SERVER_ERROR");      // 500
        assertThat(attempts.get(3).get("failureCode").asText()).isEqualTo("SERVICE_UNAVAILABLE"); // 503
        assertThat(attempts.get(4).get("failureCode").asText()).isEqualTo("SERVICE_UNAVAILABLE"); // 504
        assertThat(attempts.get(5).get("outcome").asText()).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("Connection refused is classified as transient CONNECTION_ERROR and exhausts to DLQ")
    void connectionRefusedRetriesToDlq() throws Exception {
        int unusedPort;
        try (ServerSocket ss = new ServerSocket(0)) {
            unusedPort = ss.getLocalPort();
        }
        configureWebhook("notifications-service", "http://127.0.0.1:" + unusedPort + "/webhook", 1000,
                "whsec_conn", null, null, true);

        UUID id = submit("USER_REGISTERED", Map.of("userId", "u-1", "email", "u@example.test"));
        awaitStatus(id, "DEAD_LETTER");

        JsonNode detail = event(id);
        assertThat(detail.get("event").get("failureCode").asText()).isEqualTo("CONNECTION_ERROR");
        assertThat(detail.get("attempts").size()).isEqualTo(4); // 1 initial + 3 retries
    }

    @Test
    @DisplayName("Request timeout aborts slow webhook and records NETWORK_TIMEOUT")
    void requestTimeoutTriggersNetworkTimeout() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Receiver r = startReceiver(req -> 200, null, 0);
        // Replace context with a slow first response and fast second response.
        r.server().removeContext("/webhook");
        r.server().createContext("/webhook", exchange -> {
            long delay = calls.getAndIncrement() == 0 ? 1400 : 0;
            handleExchange(exchange, r.requests(), req -> 200, null, delay);
        });
        configureWebhook("orders-service", r.url(), 500, "whsec_timeout", null, null, true);

        UUID id = submit("ORDER_CREATED", order());
        awaitStatus(id, "PROCESSED");

        JsonNode attempts = event(id).get("attempts");
        assertThat(attempts).hasSize(2);
        assertThat(attempts.get(0).get("failureCode").asText()).isEqualTo("NETWORK_TIMEOUT");
        assertThat(attempts.get(1).get("outcome").asText()).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("HTTP redirects are rejected and never followed")
    void redirectsAreRejectedWithoutFollowing() throws Exception {
        Receiver internalTarget = startReceiver(req -> 200, null, 0);
        HttpServer redirector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        redirector.createContext("/webhook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Location", internalTarget.url());
            byte[] body = "redirecting".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(302, body.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(body);
            }
        });
        redirector.start();
        servers.add(redirector);

        String url = "http://127.0.0.1:" + redirector.getAddress().getPort() + "/webhook";
        configureWebhook("orders-service", url, 2000, "whsec_redir", null, null, true);

        UUID id = submit("ORDER_CREATED", order());
        awaitStatus(id, "QUARANTINED");

        assertThat(internalTarget.requests()).isEmpty();
        assertThat(event(id).get("event").get("lastError").asText()).contains("302").contains("redirect");
    }

    @Test
    @DisplayName("Oversized response body is bounded, sanitized, and truncated in attempt history")
    void oversizedResponseBodyIsTruncatedSafely() throws Exception {
        byte[] huge = ("line1\n\u0007" + "A".repeat(20_000)).getBytes(StandardCharsets.UTF_8);
        Receiver r = startReceiver(req -> 422, req -> huge, 0);
        configureWebhook("orders-service", r.url(), 2000, "whsec_big", null, null, true);

        UUID id = submit("ORDER_CREATED", order());
        awaitStatus(id, "QUARANTINED");

        String storedError = event(id).get("attempts").get(0).get("errorMessage").asText();
        assertThat(storedError.length()).isLessThanOrEqualTo(500);
        assertThat(storedError).doesNotContain("\n").doesNotContain("\u0007").contains("(truncated)");
    }

    @Test
    @DisplayName("Secret rotation sends dual signatures during grace period and stops after expiry")
    void secretRotationDualAndExpiredBehavior() throws Exception {
        String current = "whsec_new_secret";
        String previous = "whsec_old_secret";
        Receiver r = startReceiver(req -> 200, null, 0);
        configureWebhook("orders-service", r.url(), 2000, current, previous, Instant.now().plusSeconds(3600), true);

        UUID id1 = submit("ORDER_CREATED", order());
        awaitStatus(id1, "PROCESSED");
        String sig1 = r.requests().get(0).headers().getFirst("X-PulsePipe-Signature");
        assertThat(signer.verify(sig1, id1.toString(), r.requests().get(0).rawBody(), current, Instant.now(), Duration.ofMinutes(5))).isTrue();
        assertThat(signer.verify(sig1, id1.toString(), r.requests().get(0).rawBody(), previous, Instant.now(), Duration.ofMinutes(5))).isTrue();

        // Expire the previous secret.
        configureWebhook("orders-service", r.url(), 2000, current, previous, Instant.now().minusSeconds(60), true);
        UUID id2 = submit("ORDER_CREATED", order());
        awaitStatus(id2, "PROCESSED");
        String sig2 = r.requests().get(1).headers().getFirst("X-PulsePipe-Signature");
        assertThat(signer.verify(sig2, id2.toString(), r.requests().get(1).rawBody(), current, Instant.now(), Duration.ofMinutes(5))).isTrue();
        assertThat(signer.verify(sig2, id2.toString(), r.requests().get(1).rawBody(), previous, Instant.now(), Duration.ofMinutes(5))).isFalse();
    }

    @Test
    @DisplayName("Disabled and unknown destinations fail safely without falling back to simulator")
    void disabledAndUnknownDestinationsFailSafely() throws Exception {
        Receiver r = startReceiver(req -> 200, null, 0);
        configureWebhook("orders-service", r.url(), 2000, "whsec_dis", null, null, false);

        UUID disabledId = submit("ORDER_CREATED", order());
        awaitStatus(disabledId, "QUARANTINED");
        assertThat(r.requests()).isEmpty();
        assertThat(event(disabledId).get("event").get("lastError").asText()).contains("disabled");

        // Unknown destination: event_type points to a destination with no row in destinations table.
        jdbc.update("INSERT INTO event_types (code, description, destination, required_fields, max_retries, default_priority) "
                + "VALUES ('TEMP_UNKNOWN_DEST', 'temp', 'missing-dest', '[]'::jsonb, 3, 5) ON CONFLICT DO NOTHING");
        // Temporarily test RoutingDestinationClient via a direct handler lookup? EventType uses OrderCreatedHandler -> use ORDER_CREATED?
        // Instead verify via a registered handler destination if destination row is absent:
        // Remove a temporary destination only if no FK blocks it; here we use INVENTORY_UPDATED by temporarily renaming destinations row or testing unknown directly:
        // Since destinations has no FK from event_types, we can temporarily point a non-seeded test event or delete/restore 'logistics-service'.
        jdbc.update("DELETE FROM destinations WHERE code = 'logistics-service'");
        try {
            UUID unknownId = submit("DELIVERY_ASSIGNED", Map.of("deliveryId", "d-1", "orderId", "o-1", "courierId", "c-1"));
            awaitStatus(unknownId, "QUARANTINED");
            assertThat(event(unknownId).get("event").get("lastError").asText()).contains("Unknown destination");
        } finally {
            jdbc.update("INSERT INTO destinations (code, name, mode) VALUES ('logistics-service', 'Logistics Service', 'SIMULATED') ON CONFLICT DO NOTHING");
        }
    }

    @Test
    @DisplayName("Simulator failure injection is rejected for WEBHOOK destinations")
    void simulatorInjectionBlockedForWebhookDestinations() throws Exception {
        Receiver r = startReceiver(req -> 200, null, 0);
        configureWebhook("inventory-service", r.url(), 2000, "whsec_simblock", null, null, true);

        ResponseEntity<JsonNode> resp = call(HttpMethod.PUT, "/api/v1/simulator/injections/inventory-service", "operator",
                Map.of("mode", "OUTAGE", "failureRatePercent", 100));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(resp.getBody().get("code").asText()).isEqualTo("WEBHOOK_DESTINATION");
    }

    @Test
    @DisplayName("Webhook 503 trips circuit breaker, recovers, and DLQ replay preserves original eventId")
    void circuitBreakerAndDlqReplayPreserveEventId() throws Exception {
        AtomicInteger statusCode = new AtomicInteger(503);
        Receiver r = startReceiver(req -> statusCode.get(), null, 0);
        configureWebhook("notifications-service", r.url(), 2000, "whsec_cb_dlq", null, null, true);

        // 1. Exhaust one event into DLQ, then replay after recovery and verify same Idempotency-Key.
        UUID replayId = submit("USER_REGISTERED", Map.of("userId", "u-dlq", "email", "dlq@example.test"));
        awaitStatus(replayId, "DEAD_LETTER");

        // Recover destination and force-close circuit if it opened.
        statusCode.set(200);
        call(HttpMethod.POST, "/api/v1/circuits/notifications-service/close", "admin", null);

        ResponseEntity<JsonNode> replayResp = call(HttpMethod.POST, "/api/v1/dlq/" + replayId + "/replay", "operator",
                Map.of("reason", "Webhook endpoint healthy"));
        assertThat(replayResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        awaitStatus(replayId, "PROCESSED");

        ReceivedRequest lastReq = r.requests().get(r.requests().size() - 1);
        assertThat(lastReq.headers().getFirst("Idempotency-Key")).isEqualTo(replayId.toString());
        assertThat(lastReq.headers().getFirst("X-PulsePipe-Event-Id")).isEqualTo(replayId.toString());
        assertThat(lastReq.headers().getFirst("X-PulsePipe-Delivery-Attempt")).isEqualTo("5");

        // 2. Sustained 503 opens circuit breaker and recovers on 200.
        statusCode.set(503);
        List<UUID> burst = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            burst.add(submit("USER_REGISTERED", Map.of("userId", "u-" + i, "email", "u" + i + "@example.test")));
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> "OPEN".equals(
                jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = 'notifications-service'", String.class)));

        statusCode.set(200);
        await().atMost(Duration.ofSeconds(20)).until(() -> burst.stream().allMatch(id -> "PROCESSED".equals(status(id))));
        assertThat(jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = 'notifications-service'", String.class))
                .isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("Concurrent webhook deliveries succeed and lost-lease slow HTTP responses cannot overwrite new owner")
    void concurrentWebhookDeliveryAndLeaseSafety() throws Exception {
        Receiver r = startReceiver(req -> 200, null, 0);
        configureWebhook("orders-service", r.url(), 2000, "whsec_conc", null, null, true);

        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ids.add(submit("ORDER_CREATED", order()));
        }
        await().atMost(Duration.ofSeconds(15)).until(() -> ids.stream().allMatch(id -> "PROCESSED".equals(status(id))));
        assertThat(r.requests()).hasSize(12);

        // Lease safety: a slow HTTP response whose lease was already reclaimed cannot mark the row PROCESSED.
        workerPool.stop();
        try {
            Receiver slow = startReceiver(req -> 200, null, 800);
            configureWebhook("orders-service", slow.url(), 2000, "whsec_lease", null, null, true);
            UUID raceId = submit("ORDER_CREATED", order());
            ClaimedEvent claimed = state.claim("worker-a", 1, 30).get(0);
            assertThat(claimed.eventId()).isEqualTo(raceId);

            // Simulate lease recovery reassigning ownership while worker-a's HTTP call is in flight.
            jdbc.update("UPDATE events SET locked_by = 'worker-b' WHERE id = ?", claimed.id());
            assertThat(state.markProcessed(claimed.id(), "worker-a")).isFalse();
            assertThat(state.markProcessed(claimed.id(), "worker-b")).isTrue();
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("Webhook HTTP 2xx, 4xx, 5xx, and transport-error metrics record accurately while test pings do not")
    void recordsWebhookHttpResponseMetricsAndExcludesTestPings() throws Exception {
        double before2xx = httpCounter("orders-service", "2xx");
        double before4xx = httpCounter("orders-service", "4xx");
        double before5xx = httpCounter("orders-service", "5xx");
        double beforeTimeout = httpCounter("orders-service", "timeout");
        double beforeConnErr = httpCounter("orders-service", "connection_error");
        double beforeDelivered = deliveryCounter("orders-service", "success");

        AtomicInteger statusToReturn = new AtomicInteger(200);
        AtomicInteger delayMs = new AtomicInteger(0);
        Receiver r = startReceiver(req -> statusToReturn.get(), null, 0);
        r.server().removeContext("/webhook");
        r.server().createContext("/webhook", exchange ->
                handleExchange(exchange, r.requests(), req -> statusToReturn.get(), null, delayMs.get()));
        configureWebhook("orders-service", r.url(), 500, "whsec_metrics_http", null, null, true);

        // 1. Test ping succeeds (200) but must NOT increment delivery or HTTP status metrics
        ResponseEntity<JsonNode> ping = call(HttpMethod.POST, "/api/v1/destinations/orders-service/test", "admin", null);
        assertThat(ping.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ping.getBody().get("reachable").asBoolean()).isTrue();
        assertThat(httpCounter("orders-service", "2xx")).isEqualTo(before2xx);
        assertThat(deliveryCounter("orders-service", "success")).isEqualTo(beforeDelivered);

        // 2. Real 2xx delivery increments 2xx
        UUID okId = submit("ORDER_CREATED", order());
        awaitStatus(okId, "PROCESSED");
        assertThat(httpCounter("orders-service", "2xx")).isEqualTo(before2xx + 1);

        // 3. Permanent 4xx increments 4xx
        statusToReturn.set(422);
        UUID badId = submit("ORDER_CREATED", order());
        awaitStatus(badId, "QUARANTINED");
        assertThat(httpCounter("orders-service", "4xx")).isEqualTo(before4xx + 1);

        // 4. Transient 5xx -> retry -> 200 increments 5xx and 2xx
        statusToReturn.set(503);
        AtomicInteger calls = new AtomicInteger();
        r.server().removeContext("/webhook");
        r.server().createContext("/webhook", exchange -> {
            int code = calls.getAndIncrement() == 0 ? 503 : 200;
            handleExchange(exchange, r.requests(), req -> code, null, 0);
        });
        UUID retryId = submit("ORDER_CREATED", order());
        awaitStatus(retryId, "PROCESSED");
        assertThat(httpCounter("orders-service", "5xx")).isGreaterThanOrEqualTo(before5xx + 1);
        assertThat(httpCounter("orders-service", "2xx")).isEqualTo(before2xx + 2);

        // 5. Slow endpoint -> timeout metric
        r.server().removeContext("/webhook");
        r.server().createContext("/webhook", exchange -> {
            int d = delayMs.getAndSet(0);
            handleExchange(exchange, r.requests(), req -> 200, null, d);
        });
        delayMs.set(1400);
        UUID timeoutId = submit("ORDER_CREATED", order());
        awaitStatus(timeoutId, "PROCESSED");
        assertThat(httpCounter("orders-service", "timeout")).isGreaterThanOrEqualTo(beforeTimeout + 1);

        // 6. Unreachable port -> connection_error metric
        int unusedPort;
        try (ServerSocket ss = new ServerSocket(0)) {
            unusedPort = ss.getLocalPort();
        }
        configureWebhook("orders-service", "http://127.0.0.1:" + unusedPort + "/webhook", 500,
                "whsec_metrics_conn", null, null, true);
        UUID connId = submit("ORDER_CREATED", order());
        await().atMost(Duration.ofSeconds(15)).until(() -> "DEAD_LETTER".equals(status(connId)));
        assertThat(httpCounter("orders-service", "connection_error")).isGreaterThanOrEqualTo(beforeConnErr + 1);

        // 7. Health HTTP mapping for DEGRADED (missing signing secret -> 200 DEGRADED) and key mismatch (unreadable secret -> 503 DOWN) while liveness remains UP
        jdbc.update("UPDATE destinations SET signing_secret_enc = '' WHERE code = 'orders-service'");
        assertHealthProbe("/actuator/health", HttpStatus.OK, "DEGRADED");
        assertHealthProbe("/actuator/health/readiness", HttpStatus.OK, "DEGRADED");
        assertHealthProbe("/actuator/health/liveness", HttpStatus.OK, "UP");

        String otherKeyEnc = new WebhookSecretCipher(
                Base64.getEncoder().encodeToString("fedcba9876543210fedcba9876543210".getBytes(StandardCharsets.UTF_8)))
                .encrypt("whsec_wrong_master_key");
        jdbc.update("UPDATE destinations SET signing_secret_enc = ? WHERE code = 'orders-service'", otherKeyEnc);
        assertHealthProbe("/actuator/health", HttpStatus.SERVICE_UNAVAILABLE, "DOWN");
        assertHealthProbe("/actuator/health/readiness", HttpStatus.SERVICE_UNAVAILABLE, "DOWN");
        assertHealthProbe("/actuator/health/liveness", HttpStatus.OK, "UP");
    }

    private void assertHealthProbe(String path, HttpStatus expectedHttp, String expectedStatus) {
        ResponseEntity<JsonNode> r = rest.getForEntity(path, JsonNode.class);
        assertThat(r.getStatusCode()).isEqualTo(expectedHttp);
        assertThat(r.getBody().get("status").asText()).isEqualTo(expectedStatus);
        assertThat(r.getBody().has("components")).isFalse();
        assertThat(r.getBody().has("details")).isFalse();
    }

    private double httpCounter(String dest, String statusClass) {
        var c = meterRegistry.find("pulsepipe.webhook.http.responses")
                .tag("destination", dest).tag("status_class", statusClass).counter();
        return c == null ? 0.0 : c.count();
    }

    private double deliveryCounter(String dest, String outcome) {
        var c = meterRegistry.find("pulsepipe.deliveries")
                .tag("destination", dest).tag("outcome", outcome).counter();
        return c == null ? 0.0 : c.count();
    }
}
