package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.integration.webhook.WebhookSigner;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@TestPropertySource(properties = {
        "pulsepipe.webhook.allow-local-targets=true",
        // Test-only 32-byte key (Base64 of "0123456789abcdef0123456789abcdef")
        "pulsepipe.webhook.master-key=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DestinationSecurityIntegrationTest extends AbstractIntegrationTest {

    @Autowired WebhookSigner signer;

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
        jdbc.update("DELETE FROM destinations WHERE code NOT IN ('orders-service','payments-gateway','inventory-service','notifications-service','logistics-service')");
        jdbc.update("DELETE FROM circuit_breaker_states WHERE destination NOT IN ('orders-service','payments-gateway','inventory-service','notifications-service','logistics-service')");
        destinationRegistry.refresh();
    }

    private record ReceivedRequest(String method, Headers headers, byte[] rawBody) {
    }

    private record Receiver(HttpServer server, String url, List<ReceivedRequest> requests) {
    }

    private Receiver startReceiver(Function<ReceivedRequest, Integer> statusFn,
                                   Function<ReceivedRequest, String> redirectLocationFn) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService pool = Executors.newCachedThreadPool();
        server.setExecutor(pool);
        serverPools.add(pool);
        List<ReceivedRequest> received = new CopyOnWriteArrayList<>();
        server.createContext("/webhook", exchange -> handleExchange(exchange, received, statusFn, redirectLocationFn));
        server.start();
        servers.add(server);
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/webhook";
        return new Receiver(server, url, received);
    }

    private static void handleExchange(HttpExchange exchange,
                                       List<ReceivedRequest> received,
                                       Function<ReceivedRequest, Integer> statusFn,
                                       Function<ReceivedRequest, String> redirectLocationFn) throws IOException {
        byte[] rawBody = exchange.getRequestBody().readAllBytes();
        ReceivedRequest req = new ReceivedRequest(exchange.getRequestMethod(), exchange.getRequestHeaders(), rawBody);
        received.add(req);
        int status = statusFn.apply(req);
        if (redirectLocationFn != null) {
            String location = redirectLocationFn.apply(req);
            if (location != null) {
                exchange.getResponseHeaders().add("Location", location);
            }
        }
        byte[] resp = "{\"received\":true}".getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, resp.length);
        try (OutputStream os = exchange.getResponseBody()) {
            os.write(resp);
        }
    }

    private ResponseEntity<String> rawCall(HttpMethod method, String path, String user, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (user != null) {
            h.setBearerAuth(token(user));
        }
        return rest.exchange(path, method, new HttpEntity<>(body, h), String.class);
    }

    @Test
    @DisplayName("RBAC enforces read-only access for VIEWER/OPERATOR and ADMIN-only mutations")
    void rbacEnforcesAdminMutationsAndViewerReads() throws Exception {
        Receiver receiver = startReceiver(req -> 202, null);

        // Unauthenticated requests are rejected with 401
        assertThat(call(HttpMethod.GET, "/api/v1/destinations", null, null).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(call(HttpMethod.POST, "/api/v1/destinations", null, Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);

        // VIEWER and OPERATOR can read destinations
        ResponseEntity<JsonNode> viewerList = call(HttpMethod.GET, "/api/v1/destinations", "viewer", null);
        assertThat(viewerList.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(viewerList.getBody()).isNotEmpty();

        ResponseEntity<JsonNode> operatorGet = call(HttpMethod.GET, "/api/v1/destinations/orders-service", "operator", null);
        assertThat(operatorGet.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(operatorGet.getBody().get("code").asText()).isEqualTo("orders-service");

        Map<String, Object> createReq = Map.of(
                "code", "crm-webhook",
                "name", "CRM Webhook",
                "mode", "WEBHOOK",
                "endpointUrl", receiver.url(),
                "timeoutMs", 4000,
                "customHeaders", Map.of("X-Env", "staging"),
                "enabled", true
        );
        Map<String, Object> updateReq = Map.of(
                "name", "Orders Updated",
                "mode", "SIMULATED",
                "timeoutMs", 5000,
                "customHeaders", Map.of(),
                "enabled", true
        );

        // VIEWER and OPERATOR cannot mutate
        for (String role : List.of("viewer", "operator")) {
            assertThat(call(HttpMethod.POST, "/api/v1/destinations", role, createReq).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(call(HttpMethod.PUT, "/api/v1/destinations/orders-service", role, updateReq).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(call(HttpMethod.POST, "/api/v1/destinations/orders-service/rotate-secret", role, null).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
            assertThat(call(HttpMethod.POST, "/api/v1/destinations/orders-service/test", role, null).getStatusCode())
                    .isEqualTo(HttpStatus.FORBIDDEN);
        }

        // ADMIN can create destination; circuit breaker initialized
        ResponseEntity<JsonNode> created = call(HttpMethod.POST, "/api/v1/destinations", "admin", createReq);
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String plaintextSecret = created.getBody().get("signingSecret").asText();
        assertThat(plaintextSecret).startsWith("whsec_");
        assertThat(created.getBody().get("destination").get("hasSecret").asBoolean()).isTrue();
        assertThat(created.getBody().get("destination").get("secretPrefix").asText())
                .isEqualTo(plaintextSecret.substring(0, 12));

        String cbState = jdbc.queryForObject(
                "SELECT state FROM circuit_breaker_states WHERE destination = 'crm-webhook'", String.class);
        assertThat(cbState).isEqualTo("CLOSED");

        // Duplicate destination returns 409
        assertThat(call(HttpMethod.POST, "/api/v1/destinations", "admin", createReq).getStatusCode())
                .isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("GET endpoints never expose plaintext or encrypted secrets and missing destinations return 404")
    void secretSecurityAndNotFoundHandling() throws Exception {
        Receiver receiver = startReceiver(req -> 202, null);
        ResponseEntity<JsonNode> created = call(HttpMethod.POST, "/api/v1/destinations", "admin", Map.of(
                "code", "billing-hook",
                "name", "Billing Webhook",
                "mode", "WEBHOOK",
                "endpointUrl", receiver.url(),
                "timeoutMs", 3000,
                "customHeaders", Map.of("X-App", "billing"),
                "enabled", true
        ));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String plaintext = created.getBody().get("signingSecret").asText();
        String encrypted = jdbc.queryForObject(
                "SELECT signing_secret_enc FROM destinations WHERE code = 'billing-hook'", String.class);
        assertThat(encrypted).isNotBlank().isNotEqualTo(plaintext);

        ResponseEntity<String> rawList = rawCall(HttpMethod.GET, "/api/v1/destinations", "viewer", null);
        assertThat(rawList.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rawList.getBody()).doesNotContain(plaintext);
        assertThat(rawList.getBody()).doesNotContain(encrypted);
        assertThat(rawList.getBody()).doesNotContain("signingSecretEnc");
        assertThat(rawList.getBody()).doesNotContain("previousSecretEnc");

        ResponseEntity<String> rawSingle = rawCall(HttpMethod.GET, "/api/v1/destinations/billing-hook", "admin", null);
        assertThat(rawSingle.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(rawSingle.getBody()).doesNotContain(plaintext);
        assertThat(rawSingle.getBody()).doesNotContain(encrypted);
        assertThat(rawSingle.getBody()).contains("\"hasSecret\":true");
        assertThat(rawSingle.getBody()).contains(plaintext.substring(0, 12));

        // Missing destinations return 404
        assertThat(call(HttpMethod.GET, "/api/v1/destinations/does-not-exist", "viewer", null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(call(HttpMethod.PUT, "/api/v1/destinations/does-not-exist", "admin", Map.of(
                "name", "X", "mode", "SIMULATED", "timeoutMs", 5000, "enabled", true)).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(call(HttpMethod.POST, "/api/v1/destinations/does-not-exist/rotate-secret", "admin", null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(call(HttpMethod.POST, "/api/v1/destinations/does-not-exist/test", "admin", null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("SSRF URLs, invalid timeouts, and credential or restricted custom headers are rejected")
    void validatesUrlsTimeoutsAndCustomHeaders() {
        List<String> unsafeUrls = List.of(
                "ftp://example.com/hook",
                "javascript:alert(1)",
                "https://user:pass@example.com/hook",
                "https://example.com/hook#fragment",
                "http://169.254.169.254/latest/meta-data",
                "http://10.0.0.1/hook",
                "http://192.168.1.50/hook",
                "http://224.0.0.1/hook",
                "http://0.0.0.0/hook",
                "http://metadata.google.internal/computeMetadata/v1/"
        );
        for (String url : unsafeUrls) {
            ResponseEntity<JsonNode> r = call(HttpMethod.POST, "/api/v1/destinations", "admin", Map.of(
                    "code", "ssrf-test",
                    "name", "SSRF Test",
                    "mode", "WEBHOOK",
                    "endpointUrl", url,
                    "timeoutMs", 3000,
                    "enabled", true
            ));
            assertThat(r.getStatusCode())
                    .describedAs("URL %s should be rejected", url)
                    .isIn(HttpStatus.BAD_REQUEST, HttpStatus.UNPROCESSABLE_ENTITY);
        }

        List<Map<String, String>> forbiddenHeaders = List.of(
                Map.of("Authorization", "Bearer topsecret"),
                Map.of("Proxy-Authorization", "Basic abc"),
                Map.of("Cookie", "session=123"),
                Map.of("Set-Cookie", "a=b"),
                Map.of("X-Api-Key", "my-key"),
                Map.of("X-Secret-Token", "abc"),
                Map.of("Host", "evil.internal"),
                Map.of("Content-Length", "99"),
                Map.of("Connection", "close"),
                Map.of("Transfer-Encoding", "chunked"),
                Map.of("User-Agent", "Spoofed/1.0"),
                Map.of("Idempotency-Key", "override"),
                Map.of("X-PulsePipe-Signature", "fake"),
                Map.of("X-PulsePipe-Custom", "fake"),
                Map.of("X-Good", "line1\r\nInjected: bad")
        );
        for (Map<String, String> headers : forbiddenHeaders) {
            ResponseEntity<JsonNode> r = call(HttpMethod.PUT, "/api/v1/destinations/orders-service", "admin", Map.of(
                    "name", "Orders Service",
                    "mode", "SIMULATED",
                    "timeoutMs", 5000,
                    "customHeaders", headers,
                    "enabled", true
            ));
            assertThat(r.getStatusCode())
                    .describedAs("Headers %s should be rejected", headers)
                    .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        }

        // Invalid timeout rejected by validation
        ResponseEntity<JsonNode> badTimeout = call(HttpMethod.PUT, "/api/v1/destinations/orders-service", "admin", Map.of(
                "name", "Orders Service",
                "mode", "SIMULATED",
                "timeoutMs", 100,
                "enabled", true
        ));
        assertThat(badTimeout.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    @DisplayName("Update refreshes destination cache, generates first webhook secret once, and blocks simulator injection")
    void updateRefreshesCacheAndProtectsWebhookFromSimulatorInjection() throws Exception {
        Receiver receiver = startReceiver(req -> 202, null);

        // Switching existing SIMULATED destination to WEBHOOK generates first secret once
        ResponseEntity<JsonNode> firstUpdate = call(HttpMethod.PUT, "/api/v1/destinations/orders-service", "admin", Map.of(
                "name", "Orders Webhook Live",
                "mode", "WEBHOOK",
                "endpointUrl", receiver.url(),
                "timeoutMs", 2500,
                "customHeaders", Map.of("X-Team", "checkout"),
                "enabled", true
        ));
        assertThat(firstUpdate.getStatusCode()).isEqualTo(HttpStatus.OK);
        String secret = firstUpdate.getBody().get("signingSecret").asText();
        assertThat(secret).startsWith("whsec_");

        // Cache refresh happened immediately
        assertThat(destinationRegistry.find("orders-service"))
                .isPresent()
                .get()
                .satisfies(dto -> {
                    assertThat(dto.name()).isEqualTo("Orders Webhook Live");
                    assertThat(dto.mode().name()).isEqualTo("WEBHOOK");
                    assertThat(dto.endpointUrl()).isEqualTo(receiver.url());
                    assertThat(dto.timeoutMs()).isEqualTo(2500);
                    assertThat(dto.customHeaders()).containsEntry("X-Team", "checkout");
                });

        // Subsequent update does not re-emit secret
        ResponseEntity<JsonNode> secondUpdate = call(HttpMethod.PUT, "/api/v1/destinations/orders-service", "admin", Map.of(
                "name", "Orders Webhook V2",
                "mode", "WEBHOOK",
                "endpointUrl", receiver.url(),
                "timeoutMs", 3000,
                "customHeaders", Map.of("X-Team", "checkout-v2"),
                "enabled", true
        ));
        assertThat(secondUpdate.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(secondUpdate.getBody().get("signingSecret").isNull()).isTrue();
        assertThat(destinationRegistry.find("orders-service").orElseThrow().name()).isEqualTo("Orders Webhook V2");

        // Simulator failure injection stays blocked on WEBHOOK destination
        ResponseEntity<JsonNode> injectResp = call(HttpMethod.PUT, "/api/v1/simulator/injections/orders-service", "operator", Map.of(
                "mode", "OUTAGE",
                "failureRatePercent", 100,
                "durationSeconds", 60
        ));
        assertThat(injectResp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        // Live event delivery uses updated custom headers & signing secret
        UUID eventId = submit("ORDER_CREATED", order());
        awaitStatus(eventId, "PROCESSED");
        assertThat(receiver.requests()).hasSize(1);
        ReceivedRequest req = receiver.requests().get(0);
        assertThat(req.headers().getFirst("X-Team")).isEqualTo("checkout-v2");
        assertThat(signer.verify(
                req.headers().getFirst("X-PulsePipe-Signature"),
                eventId.toString(),
                req.rawBody(),
                secret,
                Instant.now(),
                Duration.ofMinutes(5))).isTrue();
    }

    @Test
    @DisplayName("Secret rotation preserves previous-secret grace period for new and in-flight events")
    void secretRotationSupportsGracePeriodVerification() throws Exception {
        Receiver receiver = startReceiver(req -> 202, null);

        ResponseEntity<JsonNode> converted = call(HttpMethod.PUT, "/api/v1/destinations/orders-service", "admin", Map.of(
                "name", "Orders Hook",
                "mode", "WEBHOOK",
                "endpointUrl", receiver.url(),
                "timeoutMs", 2500,
                "customHeaders", Map.of(),
                "enabled", true
        ));
        String oldSecret = converted.getBody().get("signingSecret").asText();

        ResponseEntity<JsonNode> rotated = call(HttpMethod.POST, "/api/v1/destinations/orders-service/rotate-secret", "admin", null);
        assertThat(rotated.getStatusCode()).isEqualTo(HttpStatus.OK);
        String newSecret = rotated.getBody().get("signingSecret").asText();
        assertThat(newSecret).startsWith("whsec_").isNotEqualTo(oldSecret);
        assertThat(rotated.getBody().get("destination").get("hasPreviousSecret").asBoolean()).isTrue();
        assertThat(rotated.getBody().get("previousSecretExpiresAt").asText()).isNotBlank();

        UUID eventId = submit("ORDER_CREATED", order());
        awaitStatus(eventId, "PROCESSED");

        assertThat(receiver.requests()).hasSize(1);
        ReceivedRequest req = receiver.requests().get(0);
        String sigHeader = req.headers().getFirst("X-PulsePipe-Signature");
        assertThat(sigHeader).contains("t=").contains(",v1=");
        assertThat(signer.verify(sigHeader, eventId.toString(), req.rawBody(), newSecret, Instant.now(), Duration.ofMinutes(5))).isTrue();
        assertThat(signer.verify(sigHeader, eventId.toString(), req.rawBody(), oldSecret, Instant.now(), Duration.ofMinutes(5))).isTrue();
    }

    @Test
    @DisplayName("Test ping sends signed PULSEPIPE_TEST without creating events or mutating circuit health")
    void testPingUsesSecurePathAndDoesNotMutateEventsOrCircuitHealth() throws Exception {
        Receiver healthyReceiver = startReceiver(req -> 200, null);
        Receiver redirectReceiver = startReceiver(req -> 302, req -> "http://169.254.169.254/latest/meta-data");

        ResponseEntity<JsonNode> created = call(HttpMethod.PUT, "/api/v1/destinations/orders-service", "admin", Map.of(
                "name", "Orders Hook",
                "mode", "WEBHOOK",
                "endpointUrl", healthyReceiver.url(),
                "timeoutMs", 2500,
                "customHeaders", Map.of("X-Check", "ping"),
                "enabled", true
        ));
        String secret = created.getBody().get("signingSecret").asText();

        ResponseEntity<JsonNode> pingOk = call(HttpMethod.POST, "/api/v1/destinations/orders-service/test", "admin", null);
        assertThat(pingOk.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pingOk.getBody().get("reachable").asBoolean()).isTrue();
        assertThat(pingOk.getBody().get("statusCode").asInt()).isEqualTo(200);
        assertThat(healthyReceiver.requests()).hasSize(1);
        ReceivedRequest pingReq = healthyReceiver.requests().get(0);
        assertThat(pingReq.headers().getFirst("X-PulsePipe-Event-Type")).isEqualTo("PULSEPIPE_TEST");
        assertThat(pingReq.headers().getFirst("X-Check")).isEqualTo("ping");
        String pingEventId = pingReq.headers().getFirst("X-PulsePipe-Event-Id");
        assertThat(pingEventId).isNotBlank();
        assertThat(signer.verify(
                pingReq.headers().getFirst("X-PulsePipe-Signature"),
                pingEventId, pingReq.rawBody(), secret, Instant.now(), Duration.ofMinutes(5))).isTrue();

        // Point to 302 redirect receiver -> redirects are blocked by the same hardened client
        call(HttpMethod.PUT, "/api/v1/destinations/orders-service", "admin", Map.of(
                "name", "Orders Hook",
                "mode", "WEBHOOK",
                "endpointUrl", redirectReceiver.url(),
                "timeoutMs", 2500,
                "customHeaders", Map.of(),
                "enabled", true
        ));
        ResponseEntity<JsonNode> pingRedirect = call(HttpMethod.POST, "/api/v1/destinations/orders-service/test", "admin", null);
        assertThat(pingRedirect.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(pingRedirect.getBody().get("reachable").asBoolean()).isFalse();
        assertThat(pingRedirect.getBody().get("statusCode").asInt()).isEqualTo(302);
        assertThat(pingRedirect.getBody().get("detail").asText()).contains("redirect rejected");

        // Neither events nor circuit_breaker_states were mutated by test pings
        Integer eventCount = jdbc.queryForObject("SELECT COUNT(*) FROM events", Integer.class);
        assertThat(eventCount).isZero();
        Map<String, Object> cb = jdbc.queryForMap(
                "SELECT state, window_calls, window_failures, consecutive_failures, open_count FROM circuit_breaker_states WHERE destination = 'orders-service'");
        assertThat(cb.get("state")).isEqualTo("CLOSED");
        assertThat(((Number) cb.get("window_calls")).intValue()).isZero();
        assertThat(((Number) cb.get("window_failures")).intValue()).isZero();
        assertThat(((Number) cb.get("consecutive_failures")).intValue()).isZero();
        assertThat(((Number) cb.get("open_count")).intValue()).isZero();

        // Clearing signing secret in DB causes test ping and delivery to reject safely
        jdbc.update("UPDATE destinations SET signing_secret_enc = NULL, secret_prefix = NULL WHERE code = 'orders-service'");
        ResponseEntity<JsonNode> secretlessPing = call(HttpMethod.POST, "/api/v1/destinations/orders-service/test", "admin", null);
        assertThat(secretlessPing.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        // Disabled destination rejects live event delivery safely
        call(HttpMethod.PUT, "/api/v1/destinations/orders-service", "admin", Map.of(
                "name", "Orders Hook",
                "mode", "WEBHOOK",
                "endpointUrl", healthyReceiver.url(),
                "timeoutMs", 2500,
                "customHeaders", Map.of(),
                "enabled", false
        ));
        UUID id = submit("ORDER_CREATED", order());
        awaitStatus(id, "QUARANTINED");
        assertThat(healthyReceiver.requests()).hasSize(1);
    }

    @Test
    @DisplayName("Audit logs capture lifecycle changes and test outcomes without leaking secrets or signatures")
    void auditLogsRecordActionsWithoutSecrets() throws Exception {
        Receiver receiver = startReceiver(req -> 202, null);

        ResponseEntity<JsonNode> created = call(HttpMethod.POST, "/api/v1/destinations", "admin", Map.of(
                "code", "audit-hook",
                "name", "Audit Hook",
                "mode", "WEBHOOK",
                "endpointUrl", receiver.url(),
                "timeoutMs", 3000,
                "customHeaders", Map.of("X-Tag", "audit"),
                "enabled", true
        ));
        String secret1 = created.getBody().get("signingSecret").asText();

        call(HttpMethod.PUT, "/api/v1/destinations/audit-hook", "admin", Map.of(
                "name", "Audit Hook Sim",
                "mode", "SIMULATED",
                "timeoutMs", 3000,
                "customHeaders", Map.of(),
                "enabled", false
        ));
        call(HttpMethod.PUT, "/api/v1/destinations/audit-hook", "admin", Map.of(
                "name", "Audit Hook Live",
                "mode", "WEBHOOK",
                "endpointUrl", receiver.url(),
                "timeoutMs", 3000,
                "customHeaders", Map.of(),
                "enabled", true
        ));
        ResponseEntity<JsonNode> rotated = call(HttpMethod.POST, "/api/v1/destinations/audit-hook/rotate-secret", "admin", null);
        String secret2 = rotated.getBody().get("signingSecret").asText();
        call(HttpMethod.POST, "/api/v1/destinations/audit-hook/test", "admin", null);

        String encrypted = jdbc.queryForObject(
                "SELECT signing_secret_enc FROM destinations WHERE code = 'audit-hook'", String.class);
        String previousEncrypted = jdbc.queryForObject(
                "SELECT previous_secret_enc FROM destinations WHERE code = 'audit-hook'", String.class);

        List<Map<String, Object>> logs = jdbc.queryForList(
                "SELECT actor, action, entity_id, details::text AS details FROM audit_logs WHERE entity_type = 'DESTINATION' AND entity_id = 'audit-hook'");
        List<String> actions = logs.stream().map(m -> String.valueOf(m.get("action"))).toList();
        assertThat(actions).contains(
                "DESTINATION_CREATED",
                "DESTINATION_UPDATED",
                "DESTINATION_MODE_CHANGED",
                "DESTINATION_ENDPOINT_CHANGED",
                "DESTINATION_DISABLED",
                "DESTINATION_ENABLED",
                "WEBHOOK_SECRET_ROTATED",
                "WEBHOOK_TESTED");

        String allDetails = logs.stream().map(m -> String.valueOf(m.get("details"))).reduce("", String::concat);
        assertThat(allDetails).doesNotContain(secret1);
        assertThat(allDetails).doesNotContain(secret2);
        assertThat(allDetails).doesNotContain(encrypted);
        assertThat(allDetails).doesNotContain(previousEncrypted);
        assertThat(allDetails).doesNotContain("v1=");
    }
}
