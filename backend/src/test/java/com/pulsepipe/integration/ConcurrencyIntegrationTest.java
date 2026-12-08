package com.pulsepipe.integration;

import com.pulsepipe.circuitbreaker.CircuitBreakerService;
import com.pulsepipe.circuitbreaker.CircuitPermit;
import com.pulsepipe.entity.FailureCode;
import com.pulsepipe.recovery.Classification;
import com.pulsepipe.recovery.IncidentService;
import com.pulsepipe.repository.EventStateRepository;
import com.pulsepipe.worker.ClaimedEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Races that must be safe across worker threads (and, because state is in PostgreSQL, across instances). */
class ConcurrencyIntegrationTest extends AbstractIntegrationTest {
    @Autowired EventStateRepository state;
    @Autowired CircuitBreakerService circuit;
    @Autowired IncidentService incidents;

    @BeforeEach
    void stopWorkers() {
        workerPool.stop(); // the test itself plays the workers
    }

    @AfterEach
    void restartWorkers() {
        jdbc.update("UPDATE events SET status = 'PROCESSED', locked_by = NULL, lease_expires_at = NULL WHERE status = 'PROCESSING'");
        workerPool.start();
    }

    @Test
    void concurrentWorkersNeverClaimTheSameEvent() throws Exception {
        jdbc.update("""
                INSERT INTO events (event_id, tenant_id, event_type, payload, payload_hash, status, max_retries, priority, destination)
                SELECT gen_random_uuid(), 'default', 'ORDER_CREATED', '{}'::jsonb, 'h', 'PENDING', 3, (g % 10), 'orders-service'
                  FROM generate_series(1, 400) g""");
        int workers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<List<Long>>> results = new ArrayList<>();
        for (int w = 0; w < workers; w++) {
            String workerId = "test-worker-" + w;
            results.add(pool.submit(() -> {
                start.await();
                List<Long> mine = new ArrayList<>();
                while (true) {
                    List<ClaimedEvent> batch = state.claim(workerId, 7, 60);
                    if (batch.isEmpty()) return mine;
                    batch.forEach(e -> mine.add(e.id()));
                }
            }));
        }
        start.countDown();
        List<Long> all = new ArrayList<>();
        for (var f : results) all.addAll(f.get(60, TimeUnit.SECONDS));
        pool.shutdown();

        assertThat(all).hasSize(400);
        assertThat(new HashSet<>(all)).hasSize(400); // no event claimed twice
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT locked_by) FROM events", Integer.class)).isGreaterThan(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM events WHERE status = 'PROCESSING' AND attempt_count = 1", Integer.class)).isEqualTo(400);
    }

    @Test
    void claimRespectsPriorityAndSkipsOpenCircuits() {
        jdbc.update("""
                INSERT INTO events (event_id, tenant_id, event_type, payload, payload_hash, status, max_retries, priority, destination) VALUES
                (gen_random_uuid(), 'default', 'ORDER_CREATED', '{}', 'h', 'PENDING', 3, 1, 'orders-service'),
                (gen_random_uuid(), 'default', 'ORDER_CREATED', '{}', 'h', 'PENDING', 3, 9, 'orders-service'),
                (gen_random_uuid(), 'default', 'INVENTORY_UPDATED', '{}', 'h', 'PENDING', 3, 9, 'inventory-service'),
                (gen_random_uuid(), 'default', 'ORDER_CREATED', '{}', 'h', 'RETRY_SCHEDULED', 3, 9, 'orders-service')""");
        jdbc.update("UPDATE events SET next_retry_at = now() + interval '1 hour' WHERE status = 'RETRY_SCHEDULED'");
        jdbc.update("UPDATE circuit_breaker_states SET state = 'OPEN', opened_at = now() WHERE destination = 'inventory-service'");

        List<ClaimedEvent> claimed = state.claim("w", 10, 60);
        assertThat(claimed).hasSize(2); // not the open-circuit one, not the future retry
        assertThat(claimed.get(0).destination()).isEqualTo("orders-service");
        assertThat(jdbc.queryForObject("SELECT priority FROM events WHERE id = ?", Integer.class, claimed.get(0).id())).isEqualTo(9);
    }

    @Test
    void lostLeaseCannotOverwriteNewOwner() {
        jdbc.update("""
                INSERT INTO events (event_id, tenant_id, event_type, payload, payload_hash, status, max_retries, destination)
                VALUES (gen_random_uuid(), 'default', 'ORDER_CREATED', '{}', 'h', 'PENDING', 3, 'orders-service')""");
        ClaimedEvent e = state.claim("old-worker", 1, 60).get(0);
        jdbc.update("UPDATE events SET locked_by = 'new-worker' WHERE id = ?", e.id()); // lease reclaimed by someone else
        assertThat(state.markProcessed(e.id(), "old-worker")).isFalse();
        assertThat(state.renewLease(e.id(), "old-worker", 30)).isFalse();
        assertThat(state.markProcessed(e.id(), "new-worker")).isTrue();
    }

    @Test
    void concurrentFailuresOpenTheCircuitExactlyOnce() throws Exception {
        int threads = 24;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            fs.add(pool.submit(() -> {
                start.await();
                circuit.onFailure("payments-gateway", false, true, "HTTP 503");
                return null;
            }));
        }
        start.countDown();
        for (var f : fs) f.get(30, TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = 'payments-gateway'", String.class)).isEqualTo("OPEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action = 'CIRCUIT_OPEN'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT open_count FROM circuit_breaker_states WHERE destination = 'payments-gateway'", Integer.class)).isEqualTo(1);
    }

    @Test
    void halfOpenAllowsOnlyLimitedConcurrentProbes() throws Exception {
        jdbc.update("UPDATE circuit_breaker_states SET state = 'OPEN', opened_at = now() - interval '10 seconds' WHERE destination = 'payments-gateway'");
        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger probes = new AtomicInteger();
        List<Future<?>> fs = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            fs.add(pool.submit(() -> {
                start.await();
                CircuitPermit p = circuit.acquire("payments-gateway");
                if (p.allowed()) probes.incrementAndGet();
                return null;
            }));
        }
        start.countDown();
        for (var f : fs) f.get(30, TimeUnit.SECONDS);
        pool.shutdown();
        assertThat(probes.get()).isEqualTo(2); // half-open-max-calls
        assertThat(jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = 'payments-gateway'", String.class)).isEqualTo("HALF_OPEN");

        circuit.onSuccess("payments-gateway", true);
        circuit.onSuccess("payments-gateway", true);
        assertThat(jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = 'payments-gateway'", String.class)).isEqualTo("CLOSED");
    }

    @Test
    void halfOpenProbeFailureReopensCircuit() {
        jdbc.update("UPDATE circuit_breaker_states SET state = 'OPEN', opened_at = now() - interval '10 seconds' WHERE destination = 'logistics-service'");
        assertThat(circuit.acquire("logistics-service").probe()).isTrue();
        circuit.onFailure("logistics-service", true, true, "timeout");
        assertThat(jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = 'logistics-service'", String.class)).isEqualTo("OPEN");
        assertThat(circuit.acquire("logistics-service").allowed()).isFalse();
    }

    @Test
    void permanentFailuresDoNotTripTheCircuit() {
        for (int i = 0; i < 10; i++) circuit.onFailure("orders-service", false, false, "HTTP 422");
        assertThat(jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = 'orders-service'", String.class)).isEqualTo("CLOSED");
    }

    @Test
    void concurrentIncidentReportsAreDeduplicated() throws Exception {
        Classification c = Classification.of(FailureCode.SERVICE_UNAVAILABLE, "r", "HTTP 503 from x");
        ExecutorService pool = Executors.newFixedThreadPool(10);
        List<Future<Long>> fs = new ArrayList<>();
        for (int i = 0; i < 10; i++) fs.add(pool.submit(() -> incidents.recordEventFailure("payments-gateway", "PAYMENT_COMPLETED", c, "DEAD_LETTER")));
        Set<Long> ids = new HashSet<>();
        for (var f : fs) ids.add(f.get(30, TimeUnit.SECONDS));
        pool.shutdown();
        assertThat(ids).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT occurrences FROM incidents", Integer.class)).isEqualTo(10);
        assertThat(jdbc.queryForObject("SELECT severity FROM incidents", String.class)).isEqualTo("HIGH");
    }
}
