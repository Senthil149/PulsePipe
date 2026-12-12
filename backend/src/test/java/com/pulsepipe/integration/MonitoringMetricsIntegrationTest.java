package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.monitoring.MonitoringHealthService;
import com.pulsepipe.monitoring.PulsePipeMetrics;
import com.pulsepipe.scheduler.LeaseRecoveryScheduler;
import com.pulsepipe.worker.ClaimedEvent;
import com.pulsepipe.repository.EventStateRepository;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.annotation.DirtiesContext;

import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@AutoConfigureObservability
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class MonitoringMetricsIntegrationTest extends AbstractIntegrationTest {

    @Autowired PulsePipeMetrics pulsePipeMetrics;
    @Autowired MeterRegistry meterRegistry;
    @Autowired MonitoringHealthService healthService;
    @Autowired EventStateRepository eventStateRepository;
    @Autowired LeaseRecoveryScheduler leaseRecoveryScheduler;

    private ResponseEntity<String> getText(String path, String user) {
        HttpHeaders h = new HttpHeaders();
        if (user != null) {
            h.setBearerAuth(token(user));
        }
        return rest.exchange(path, HttpMethod.GET, new HttpEntity<>(h), String.class);
    }

    @Test
    @DisplayName("Prometheus and Actuator metrics endpoints enforce ADMIN RBAC while /actuator/health remains minimal")
    void prometheusAndHealthEndpointSecurity() {
        // Public health remains minimal (show-details: never)
        ResponseEntity<JsonNode> publicHealth = rest.getForEntity("/actuator/health", JsonNode.class);
        assertThat(publicHealth.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(publicHealth.getBody().get("status").asText()).isEqualTo("UP");
        assertThat(publicHealth.getBody().has("components")).isFalse();
        assertThat(publicHealth.getBody().has("details")).isFalse();

        // Unauthenticated metrics endpoints rejected with 401
        assertThat(rest.getForEntity("/actuator/prometheus", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.getForEntity("/actuator/prometheus/", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.getForEntity("/actuator/metrics", String.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);

        // VIEWER and OPERATOR rejected with 403 on both /actuator/prometheus and /actuator/prometheus/
        assertThat(getText("/actuator/prometheus", "viewer").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(getText("/actuator/prometheus/", "viewer").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(getText("/actuator/prometheus", "operator").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(getText("/actuator/prometheus/", "operator").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(getText("/actuator/metrics", "operator").getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // API key rejected with 403
        String apiKey = call(HttpMethod.POST, "/api/v1/api-keys", "admin", Map.of("name", "m-key", "tenantId", "t1"))
                .getBody().get("plaintextKey").asText();
        assertThat(withApiKey(HttpMethod.GET, "/actuator/prometheus", apiKey, null).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(withApiKey(HttpMethod.GET, "/actuator/prometheus/", apiKey, null).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // ADMIN can scrape Prometheus & read Actuator metrics; trailing slash returns 404 cleanly (trailing-slash matching disabled)
        ResponseEntity<String> prom = getText("/actuator/prometheus", "admin");
        assertThat(prom.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(prom.getBody()).contains("pulsepipe_events_queue_depth");
        assertThat(prom.getBody()).contains("pulsepipe_metrics_snapshot_last_success_seconds");
        assertThat(prom.getBody()).contains("pulsepipe_metrics_snapshot_errors_total");
        assertThat(getText("/actuator/prometheus/", "admin").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        ResponseEntity<JsonNode> metricsList = call(HttpMethod.GET, "/actuator/metrics", "admin", null);
        assertThat(metricsList.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(metricsList.getBody().toString()).contains("pulsepipe.events.queue.depth");
    }

    @Test
    @DisplayName("Instrumentation records ingestion, delivery, retry, DLQ, lease expiry, and circuit metrics safely")
    void workflowMetricsReflectRealProcessingAndNeverLeakSecrets() {
        double beforeAccepted = counterValue("pulsepipe.events.ingested", "outcome", "accepted");
        double beforeDuplicate = counterValue("pulsepipe.events.ingested", "outcome", "duplicate");
        double beforeRejected = counterValue("pulsepipe.events.ingested", "outcome", "rejected");
        double beforeRetries = counterValue("pulsepipe.retries.scheduled", "destination", "payments-gateway");
        double beforeDlq = counterValue("pulsepipe.dlq.entered", "destination", "payments-gateway", "status", "DEAD_LETTER");
        double beforeQuarantined = counterValue("pulsepipe.dlq.entered", "destination", "payments-gateway", "status", "QUARANTINED");
        double beforeLeases = counterValue("pulsepipe.leases.expired", "destination", "orders-service");
        double beforeOpens = counterValue("pulsepipe.circuit.transitions", "destination", "payments-gateway", "from", "CLOSED", "to", "OPEN");

        // 1. Ingestion accepted + duplicate + rejected
        String idemKey = "metrics-idem-" + UUID.randomUUID();
        ResponseEntity<JsonNode> first = call(HttpMethod.POST, "/api/v1/events", "operator",
                Map.of("eventType", "ORDER_CREATED", "idempotencyKey", idemKey, "payload", order()));
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        UUID okId = UUID.fromString(first.getBody().get("eventId").asText());
        awaitStatus(okId, "PROCESSED");

        ResponseEntity<JsonNode> dup = call(HttpMethod.POST, "/api/v1/events", "operator",
                Map.of("eventType", "ORDER_CREATED", "idempotencyKey", idemKey, "payload", order()));
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.OK);

        ResponseEntity<JsonNode> bad = call(HttpMethod.POST, "/api/v1/events", "operator",
                Map.of("eventType", "ORDER_CREATED", "payload", Map.of("orderId", "only-id")));
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);

        // 2. Transient retry -> success
        UUID retryId = submit("PAYMENT_COMPLETED", payment("SERVER_ERROR", 1));
        awaitStatus(retryId, "PROCESSED");

        // 3. Permanent rejection -> QUARANTINED
        UUID permId = submit("PAYMENT_COMPLETED", payment("PERMANENT_REJECTION", null));
        awaitStatus(permId, "QUARANTINED");

        // 4. Outage -> retries exhausted -> DEAD_LETTER + CLOSED -> OPEN circuit transition
        UUID outageId = submit("PAYMENT_COMPLETED", payment("OUTAGE", null));
        awaitStatus(outageId, "DEAD_LETTER");
        assertThat(counterValue("pulsepipe.dlq.entered", "destination", "payments-gateway", "status", "DEAD_LETTER"))
                .isGreaterThanOrEqualTo(beforeDlq + 1);
        assertThat(counterValue("pulsepipe.circuit.transitions", "destination", "payments-gateway", "from", "CLOSED", "to", "OPEN"))
                .isGreaterThanOrEqualTo(beforeOpens + 1);

        // 5. Lease expiry & recovery
        workerPool.stop();
        try {
            UUID leasedId = submit("ORDER_CREATED", order());
            ClaimedEvent claimed = eventStateRepository.claim("dead-test-w", 1, 60).get(0);
            jdbc.update("UPDATE events SET lease_expires_at = now() - interval '2 seconds' WHERE id = ?", claimed.id());
            int recovered = leaseRecoveryScheduler.recover();
            assertThat(recovered).isGreaterThanOrEqualTo(1);
            assertThat(status(leasedId)).isEqualTo("PENDING");
        } finally {
            workerPool.start();
        }

        pulsePipeMetrics.refreshSnapshot();
        ResponseEntity<String> scrape = getText("/actuator/prometheus", "admin");
        assertThat(scrape.getStatusCode()).isEqualTo(HttpStatus.OK);
        String body = scrape.getBody();

        assertThat(counterValue("pulsepipe.events.ingested", "outcome", "accepted")).isGreaterThanOrEqualTo(beforeAccepted + 5);
        assertThat(counterValue("pulsepipe.events.ingested", "outcome", "duplicate")).isEqualTo(beforeDuplicate + 1);
        assertThat(counterValue("pulsepipe.events.ingested", "outcome", "rejected")).isEqualTo(beforeRejected + 1);
        assertThat(counterValue("pulsepipe.retries.scheduled", "destination", "payments-gateway")).isGreaterThanOrEqualTo(beforeRetries + 1);
        assertThat(counterValue("pulsepipe.dlq.entered", "destination", "payments-gateway", "status", "QUARANTINED")).isEqualTo(beforeQuarantined + 1);
        assertThat(counterValue("pulsepipe.leases.expired", "destination", "orders-service")).isEqualTo(beforeLeases + 1);
        assertThat(meterRegistry.find("pulsepipe.webhook.http.responses").tag("destination", "orders-service").counters()).isEmpty();

        assertThat(body).contains("pulsepipe_deliveries_total");
        assertThat(body).contains("pulsepipe_delivery_duration_seconds");
        assertThat(body).contains("pulsepipe_circuit_transitions_total");
        assertThat(body).contains("pulsepipe_metrics_snapshot_last_success_seconds");

        // Ensure no event IDs, worker IDs, JWTs, or payload fragments appear in Prometheus output
        assertThat(body).doesNotContain(okId.toString());
        assertThat(body).doesNotContain("dead-test-w");
        assertThat(body).doesNotContain("test-admin-pw");
        assertThat(body).doesNotContain("whsec_");
    }

    @Test
    @DisplayName("Health, readiness, and liveness HTTP mappings reflect UP, DEGRADED, and DOWN states cleanly")
    void customHealthIndicatorsReflectDatabaseState() {
        assertThat(healthService.evaluateWorkerPool().getStatus()).isEqualTo(Status.UP);
        assertThat(healthService.evaluateLeaseBacklog().getStatus()).isEqualTo(Status.UP);
        assertThat(healthService.evaluateWebhookCrypto().getStatus()).isEqualTo(Status.UP);

        // 1. UP -> HTTP 200 UP across health, readiness, and liveness
        assertHealthEndpoint("/actuator/health", HttpStatus.OK, "UP");
        assertHealthEndpoint("/actuator/health/readiness", HttpStatus.OK, "UP");
        assertHealthEndpoint("/actuator/health/liveness", HttpStatus.OK, "UP");

        // 2. Stopping WorkerPool + expired processing lease -> leaseBacklog DEGRADED, workerPool DOWN -> aggregate & readiness 503 DOWN while liveness stays 200 UP
        UUID id = submit("ORDER_CREATED", order());
        workerPool.stop();
        try {
            jdbc.update("UPDATE events SET status = 'PROCESSING', locked_by = 'w-stuck', lease_expires_at = now() - interval '5 seconds' WHERE event_id = ?", id);
            assertThat(healthService.evaluateLeaseBacklog().getStatus()).isEqualTo(MonitoringHealthService.DEGRADED);
            assertThat(healthService.evaluateWorkerPool().getStatus()).isEqualTo(Status.DOWN);
            assertHealthEndpoint("/actuator/health", HttpStatus.SERVICE_UNAVAILABLE, "DOWN");
            assertHealthEndpoint("/actuator/health/readiness", HttpStatus.SERVICE_UNAVAILABLE, "DOWN");
            assertHealthEndpoint("/actuator/health/liveness", HttpStatus.OK, "UP");

            // Exceed down-age threshold -> leaseBacklog also DOWN (503)
            jdbc.update("UPDATE events SET lease_expires_at = now() - interval '300 seconds' WHERE event_id = ?", id);
            assertThat(healthService.evaluateLeaseBacklog().getStatus()).isEqualTo(Status.DOWN);
            assertHealthEndpoint("/actuator/health", HttpStatus.SERVICE_UNAVAILABLE, "DOWN");
            assertHealthEndpoint("/actuator/health/readiness", HttpStatus.SERVICE_UNAVAILABLE, "DOWN");
            assertHealthEndpoint("/actuator/health/liveness", HttpStatus.OK, "UP");

            // Clean up expired lease -> leaseBacklog UP
            jdbc.update("UPDATE events SET status = 'PROCESSED', locked_by = NULL, lease_expires_at = NULL WHERE event_id = ?", id);
            assertThat(healthService.evaluateLeaseBacklog().getStatus()).isEqualTo(Status.UP);
        } finally {
            workerPool.start();
        }

        // Enabling a WEBHOOK destination without PULSEPIPE_WEBHOOK_MASTER_KEY marks webhookCrypto & readiness DOWN (503)
        jdbc.update("UPDATE destinations SET mode = 'WEBHOOK', endpoint_url = 'https://hooks.example.com/e', enabled = TRUE WHERE code = 'orders-service'");
        assertThat(healthService.evaluateWebhookCrypto().getStatus()).isEqualTo(Status.DOWN);
        assertHealthEndpoint("/actuator/health", HttpStatus.SERVICE_UNAVAILABLE, "DOWN");
        assertHealthEndpoint("/actuator/health/readiness", HttpStatus.SERVICE_UNAVAILABLE, "DOWN");
        assertHealthEndpoint("/actuator/health/liveness", HttpStatus.OK, "UP");
    }

    private void assertHealthEndpoint(String path, HttpStatus expectedHttp, String expectedStatus) {
        ResponseEntity<JsonNode> r = rest.getForEntity(path, JsonNode.class);
        assertThat(r.getStatusCode()).isEqualTo(expectedHttp);
        assertThat(r.getBody().get("status").asText()).isEqualTo(expectedStatus);
        assertThat(r.getBody().has("components")).isFalse();
        assertThat(r.getBody().has("details")).isFalse();
    }

    private double counterValue(String name, String... tags) {
        var found = meterRegistry.find(name).tags(tags).counter();
        return found == null ? 0.0 : found.count();
    }
}
