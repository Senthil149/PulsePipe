package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.circuitbreaker.CircuitBreakerService;
import com.pulsepipe.circuitbreaker.CircuitPermit;
import com.pulsepipe.circuitbreaker.CircuitTransitionHandler;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.integration.simulator.FailureMode;
import com.pulsepipe.repository.EventStateRepository;
import com.pulsepipe.worker.ClaimedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class CircuitBreakerIntegrationTest extends AbstractIntegrationTest {

    @Autowired CircuitBreakerService circuit;
    @Autowired CircuitTransitionHandler transitionHandler;
    @Autowired EventStateRepository state;

    private CircuitBreakerService productionConfiguredBreaker() {
        PulsePipeProperties props = new PulsePipeProperties(
                null, null, null,
                new PulsePipeProperties.Circuit(5, 20, 15, 50, 20, 2, 2, 20),
                null, null, null, null, null);
        return new CircuitBreakerService(jdbc, props, transitionHandler);
    }

    @Test
    @DisplayName("Healthy traffic keeps circuit CLOSED with zero failure rate")
    void healthyTrafficKeepsCircuitClosed() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            ids.add(submit("ORDER_CREATED", order()));
        }
        await().atMost(Duration.ofSeconds(15)).until(() -> ids.stream().allMatch(id -> "PROCESSED".equals(status(id))));

        JsonNode c = circuitJson("orders-service");
        assertThat(c.get("state").asText()).isEqualTo("CLOSED");
        assertThat(c.get("windowCalls").asInt()).isEqualTo(10); // test slidingWindowSize = 10
        assertThat(c.get("windowFailures").asInt()).isZero();
        assertThat(c.get("failureRatePercent").asDouble()).isZero();
        assertThat(c.get("openCount").asInt()).isZero();
    }

    @Test
    @DisplayName("Sustained outage opens the circuit and isolates other destinations")
    void sustainedOutageOpensAndIsolatesIndependentDestinations() {
        injections.set("orders-service", FailureMode.OUTAGE, 100, null, null);
        List<UUID> orderIds = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            orderIds.add(submit("ORDER_CREATED", order()));
        }
        await().atMost(Duration.ofSeconds(10)).until(() -> "OPEN".equals(circuitState("orders-service")));

        // Another destination stays completely unaffected.
        UUID paymentId = submit("PAYMENT_COMPLETED", payment(null, null));
        awaitStatus(paymentId, "PROCESSED");
        assertThat(circuitState("payments-gateway")).isEqualTo("CLOSED");

        // Waiting events for orders-service are held without dead-lettering.
        assertThat(orderIds).allSatisfy(id -> assertThat(status(id)).isIn("PENDING", "RETRY_SCHEDULED", "PROCESSING"));
    }

    @Test
    @DisplayName("Intermittent failures below threshold stay CLOSED and cross-threshold failures open")
    void intermittentFailuresFollowRollingRateAndEvictOldFailures() {
        workerPool.stop();
        try {
            CircuitBreakerService prod = productionConfiguredBreaker();
            // 30% failures (6 F, 14 S) across 20 calls: even with 5 consecutive failures inside, rate is 30% < 50%.
            for (int i = 0; i < 5; i++) prod.onFailure("orders-service", false, true, "503");
            for (int i = 0; i < 14; i++) prod.onSuccess("orders-service", false);
            prod.onFailure("orders-service", false, true, "503");

            JsonNode healthy = circuitJson("orders-service");
            assertThat(healthy.get("state").asText()).isEqualTo("CLOSED");
            assertThat(healthy.get("windowCalls").asInt()).isEqualTo(20);
            assertThat(healthy.get("windowFailures").asInt()).isEqualTo(6);
            assertThat(healthy.get("failureRatePercent").asDouble()).isEqualTo(30.0);

            // Evict old failures with successes so rate drops further.
            for (int i = 0; i < 5; i++) prod.onSuccess("orders-service", false);
            assertThat(circuitJson("orders-service").get("windowFailures").asInt()).isEqualTo(1);

            // Now push failure rate to >= 50% over 20 calls (9 more failures -> 10/20 = 50%).
            for (int i = 0; i < 9; i++) prod.onFailure("orders-service", false, true, "503");
            assertThat(circuitState("orders-service")).isEqualTo("OPEN");
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("Concurrent failures open the circuit exactly once without corrupting window state")
    void concurrentFailuresOpenExactlyOnce() throws Exception {
        workerPool.stop();
        try {
            int threads = 24;
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    circuit.onFailure("logistics-service", false, true, "503");
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> f : futures) f.get(20, TimeUnit.SECONDS);
            pool.shutdown();

            assertThat(circuitState("logistics-service")).isEqualTo("OPEN");
            assertThat(jdbc.queryForObject("SELECT open_count FROM circuit_breaker_states WHERE destination = 'logistics-service'", Integer.class))
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action = 'CIRCUIT_OPEN' AND entity_id = 'logistics-service'", Integer.class))
                    .isEqualTo(1);
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("HALF_OPEN recovers to CLOSED, resets window, and reopens on transient probe failure")
    void halfOpenSuccessfulAndFailedRecovery() {
        workerPool.stop();
        try {
            jdbc.update("UPDATE circuit_breaker_states SET state = 'OPEN', opened_at = now() - interval '10 seconds', "
                    + "window_outcomes = 'FFF', window_calls = 3, window_failures = 3 WHERE destination = 'inventory-service'");

            CircuitPermit p1 = circuit.acquire("inventory-service");
            CircuitPermit p2 = circuit.acquire("inventory-service");
            assertThat(p1.probe()).isTrue();
            assertThat(p2.probe()).isTrue();
            assertThat(circuit.acquire("inventory-service").allowed()).isFalse();

            // Fail probe -> reopens immediately.
            circuit.onFailure("inventory-service", true, true, "timeout");
            assertThat(circuitState("inventory-service")).isEqualTo("OPEN");

            // Elapse open duration again, then succeed 2 probes -> CLOSED with reset window.
            jdbc.update("UPDATE circuit_breaker_states SET opened_at = now() - interval '10 seconds' WHERE destination = 'inventory-service'");
            assertThat(circuit.acquire("inventory-service").probe()).isTrue();
            assertThat(circuit.acquire("inventory-service").probe()).isTrue();
            circuit.onSuccess("inventory-service", true);
            circuit.onSuccess("inventory-service", true);

            JsonNode recovered = circuitJson("inventory-service");
            assertThat(recovered.get("state").asText()).isEqualTo("CLOSED");
            assertThat(recovered.get("windowCalls").asInt()).isZero();
            assertThat(recovered.get("windowFailures").asInt()).isZero();
            assertThat(recovered.get("halfOpenInFlight").asInt()).isZero();
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("Trailing in-flight probe does not lose its result after circuit closes")
    void trailingInFlightProbeUpdatesNewlyClosedWindow() {
        workerPool.stop();
        try {
            PulsePipeProperties props = new PulsePipeProperties(
                    null, null, null,
                    new PulsePipeProperties.Circuit(5, 10, 3, 50, 1, 2, 1, 20),
                    null, null, null, null, null);
            CircuitBreakerService cb = new CircuitBreakerService(jdbc, props, transitionHandler);
            jdbc.update("UPDATE circuit_breaker_states SET state = 'OPEN', opened_at = now() - interval '5 seconds' WHERE destination = 'orders-service'");

            CircuitPermit probe1 = cb.acquire("orders-service");
            CircuitPermit probe2 = cb.acquire("orders-service");
            assertThat(probe1.probe()).isTrue();
            assertThat(probe2.probe()).isTrue();

            // Probe 1 closes circuit (threshold = 1).
            cb.onSuccess("orders-service", true);
            assertThat(circuitState("orders-service")).isEqualTo("CLOSED");

            // Probe 2 finishes late with a transient failure: its failure must be recorded in the CLOSED window.
            cb.onFailure("orders-service", true, true, "late-503");
            JsonNode c = circuitJson("orders-service");
            assertThat(c.get("windowCalls").asInt()).isEqualTo(1);
            assertThat(c.get("windowFailures").asInt()).isEqualTo(1);
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("HALF_OPEN neutral probe releases slot without incrementing recovery progress")
    void halfOpenNeutralProbeReleasesSlotSafely() {
        workerPool.stop();
        try {
            jdbc.update("UPDATE circuit_breaker_states SET state = 'HALF_OPEN', half_open_in_flight = 0, half_open_successes = 0 "
                    + "WHERE destination = 'payments-gateway'");
            CircuitPermit probe = circuit.acquire("payments-gateway");
            assertThat(probe.probe()).isTrue();

            circuit.onNeutral("payments-gateway", true);

            JsonNode c = circuitJson("payments-gateway");
            assertThat(c.get("state").asText()).isEqualTo("HALF_OPEN");
            assertThat(c.get("halfOpenInFlight").asInt()).isZero();
            assertThat(c.get("halfOpenSuccesses").asInt()).isZero();
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("Force-close records accurate previous state for both OPEN and HALF_OPEN")
    void forceCloseRecordsActualPreviousState() {
        workerPool.stop();
        try {
            jdbc.update("UPDATE circuit_breaker_states SET state = 'OPEN', opened_at = now(), open_count = 1 WHERE destination = 'orders-service'");
            ResponseEntity<JsonNode> fromOpen = call(HttpMethod.POST, "/api/v1/circuits/orders-service/close", "admin", null);
            assertThat(fromOpen.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(circuitState("orders-service")).isEqualTo("CLOSED");
            String openDetails = jdbc.queryForObject(
                    "SELECT details::text FROM audit_logs WHERE action = 'CIRCUIT_CLOSED' AND entity_id = 'orders-service' ORDER BY id DESC LIMIT 1",
                    String.class);
            assertThat(openDetails).contains("\"from\": \"OPEN\"");

            jdbc.update("UPDATE circuit_breaker_states SET state = 'HALF_OPEN', half_open_in_flight = 1, open_count = 2 WHERE destination = 'payments-gateway'");
            ResponseEntity<JsonNode> fromHalfOpen = call(HttpMethod.POST, "/api/v1/circuits/payments-gateway/close", "admin", null);
            assertThat(fromHalfOpen.getStatusCode()).isEqualTo(HttpStatus.OK);
            assertThat(circuitState("payments-gateway")).isEqualTo("CLOSED");
            String halfOpenDetails = jdbc.queryForObject(
                    "SELECT details::text FROM audit_logs WHERE action = 'CIRCUIT_CLOSED' AND entity_id = 'payments-gateway' ORDER BY id DESC LIMIT 1",
                    String.class);
            assertThat(halfOpenDetails).contains("\"from\": \"HALF_OPEN\"");
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("Claim query skips HALF_OPEN destinations when probe slots are full")
    void claimSkipsHalfOpenWhenProbeSlotsAreFull() {
        workerPool.stop();
        try {
            submit("ORDER_CREATED", order());
            jdbc.update("UPDATE circuit_breaker_states SET state = 'HALF_OPEN', half_open_in_flight = 2 WHERE destination = 'orders-service'");

            List<ClaimedEvent> claimed = state.claim("w-1", 10, 30, 2);
            assertThat(claimed).isEmpty();

            jdbc.update("UPDATE circuit_breaker_states SET half_open_in_flight = 1 WHERE destination = 'orders-service'");
            List<ClaimedEvent> allowed = state.claim("w-1", 10, 30, 2);
            assertThat(allowed).hasSize(1);
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("Flyway V4 rolling-window columns and constraints exist on circuit_breaker_states")
    void v4MigrationColumnsAndConstraintsExist() {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.columns WHERE table_name = 'circuit_breaker_states' "
                        + "AND column_name IN ('window_outcomes', 'window_calls', 'window_failures')",
                Integer.class);
        assertThat(count).isEqualTo(3);

        Integer migrationApplied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '4' AND success = true",
                Integer.class);
        assertThat(migrationApplied).isEqualTo(1);
    }

    private String circuitState(String destination) {
        return jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = ?", String.class, destination);
    }

    private JsonNode circuitJson(String destination) {
        JsonNode list = call(HttpMethod.GET, "/api/v1/circuits", "viewer", null).getBody();
        for (JsonNode n : list) {
            if (destination.equals(n.get("destination").asText())) {
                return n;
            }
        }
        throw new AssertionError("Circuit not found: " + destination);
    }
}
