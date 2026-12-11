package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsepipe.integration.DestinationRegistry;
import com.pulsepipe.integration.simulator.FailureInjectionRegistry;
import com.pulsepipe.recovery.PlaybookRegistry;
import com.pulsepipe.worker.WorkerPool;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.PostgreSQLContainer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static org.awaitility.Awaitility.await;

/**
 * Integration tests run the real application against a real PostgreSQL:
 * - an existing database when PULSEPIPE_TEST_DB_URL is set,
 * - a Testcontainers PostgreSQL 16 container when Docker is available, or
 * - an in-process EmbeddedPostgres instance when Docker is not installed locally.
 * One Spring context is shared by all integration tests.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
public abstract class AbstractIntegrationTest {
    static final PostgreSQLContainer<?> POSTGRES;
    static final EmbeddedPostgres EMBEDDED_POSTGRES;

    static {
        if (System.getenv("PULSEPIPE_TEST_DB_URL") != null) {
            POSTGRES = null;
            EMBEDDED_POSTGRES = null;
        } else if (isDockerAvailable()) {
            POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine").withDatabaseName("pulsepipe").withUsername("pulsepipe").withPassword(java.util.UUID.randomUUID().toString());
            POSTGRES.start();
            EMBEDDED_POSTGRES = null;
        } else {
            POSTGRES = null;
            try {
                EMBEDDED_POSTGRES = EmbeddedPostgres.builder().start();
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to start embedded PostgreSQL for tests", e);
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    EMBEDDED_POSTGRES.close();
                } catch (IOException ignored) {
                }
            }));
        }
    }

    private static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Throwable ignored) {
            return false;
        }
    }

    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", AbstractIntegrationTest::jdbcUrl);
        registry.add("spring.datasource.username", AbstractIntegrationTest::dbUser);
        registry.add("spring.datasource.password", AbstractIntegrationTest::dbPassword);
    }

    public static String jdbcUrl() {
        if (POSTGRES != null) {
            return POSTGRES.getJdbcUrl();
        }
        if (EMBEDDED_POSTGRES != null) {
            return EMBEDDED_POSTGRES.getJdbcUrl("postgres", "postgres");
        }
        return System.getenv("PULSEPIPE_TEST_DB_URL");
    }

    public static String dbUser() {
        if (POSTGRES != null) {
            return POSTGRES.getUsername();
        }
        if (EMBEDDED_POSTGRES != null) {
            return "postgres";
        }
        return env("PULSEPIPE_TEST_DB_USERNAME", "pulsepipe");
    }

    public static String dbPassword() {
        if (POSTGRES != null) {
            return POSTGRES.getPassword();
        }
        if (EMBEDDED_POSTGRES != null) {
            return "postgres";
        }
        return env("PULSEPIPE_TEST_DB_PASSWORD", "pulsepipe");
    }

    private static String env(String k, String d) {
        String v = System.getenv(k);
        return v == null ? d : v;
    }

    @Autowired protected TestRestTemplate rest;
    @Autowired protected JdbcTemplate jdbc;
    @Autowired protected ObjectMapper mapper;
    @Autowired protected FailureInjectionRegistry injections;
    @Autowired protected WorkerPool workerPool;
    @Autowired protected PlaybookRegistry playbooks;
    @Autowired protected DestinationRegistry destinationRegistry;

    private static final Map<String, String> tokens = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<WorkerPool> REGISTERED_POOLS = java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());

    @BeforeEach
    void resetState() {
        REGISTERED_POOLS.add(workerPool);
        synchronized (REGISTERED_POOLS) {
            for (WorkerPool pool : REGISTERED_POOLS) {
                if (pool != workerPool && pool.isRunning()) {
                    pool.stop();
                }
            }
        }
        if (!workerPool.isRunning()) {
            workerPool.start();
        }
        injections.clearAll();
        jdbc.execute("TRUNCATE events, event_attempts, recovery_approvals, recovery_actions, incidents, audit_logs, api_keys RESTART IDENTITY CASCADE");
        jdbc.update("UPDATE circuit_breaker_states SET state = 'CLOSED', consecutive_failures = 0, half_open_in_flight = 0, "
                + "half_open_successes = 0, window_outcomes = '', window_calls = 0, window_failures = 0, opened_at = NULL, open_count = 0");
        jdbc.update("DELETE FROM destinations WHERE code NOT IN ('orders-service','payments-gateway','inventory-service','notifications-service','logistics-service')");
        jdbc.update("DELETE FROM circuit_breaker_states WHERE destination NOT IN ('orders-service','payments-gateway','inventory-service','notifications-service','logistics-service')");
        jdbc.update("UPDATE destinations SET mode = 'SIMULATED', endpoint_url = NULL, timeout_ms = 5000, "
                + "custom_headers = '{}'::jsonb, enabled = TRUE, signing_secret_enc = NULL, secret_prefix = NULL, "
                + "previous_secret_enc = NULL, previous_secret_expires_at = NULL "
                + "WHERE code IN ('orders-service','payments-gateway','inventory-service','notifications-service','logistics-service')");
        jdbc.update("UPDATE recovery_playbooks SET enabled = TRUE, cooldown_seconds = CASE code WHEN 'DESTINATION_RECOVERED' THEN 30 ELSE 0 END");
        playbooks.refresh();
        destinationRegistry.refresh();
    }

    protected String token(String user) {
        return tokens.computeIfAbsent(user, u -> {
            ResponseEntity<JsonNode> r = rest.postForEntity("/api/v1/auth/login",
                    Map.of("username", u, "password", "test-" + u + "-pw"), JsonNode.class);
            if (!r.getStatusCode().is2xxSuccessful()) {
                throw new IllegalStateException("login failed for " + u + ": " + r.getStatusCode());
            }
            return r.getBody().get("token").asText();
        });
    }

    protected ResponseEntity<JsonNode> call(HttpMethod method, String path, String user, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        if (user != null) {
            h.setBearerAuth(token(user));
        }
        return rest.exchange(path, method, new HttpEntity<>(body, h), JsonNode.class);
    }

    protected ResponseEntity<JsonNode> withApiKey(HttpMethod method, String path, String apiKey, Object body) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-API-Key", apiKey);
        return rest.exchange(path, method, new HttpEntity<>(body, h), JsonNode.class);
    }

    protected UUID submit(String eventType, Map<String, Object> payload) {
        ResponseEntity<JsonNode> r = call(HttpMethod.POST, "/api/v1/events", "operator", Map.of("eventType", eventType, "payload", payload));
        if (r.getStatusCode() != HttpStatus.ACCEPTED) {
            throw new IllegalStateException("submit failed: " + r.getStatusCode() + " " + r.getBody());
        }
        return UUID.fromString(r.getBody().get("eventId").asText());
    }

    protected JsonNode event(UUID id) {
        return call(HttpMethod.GET, "/api/v1/events/" + id, "operator", null).getBody();
    }

    protected String status(UUID id) {
        return jdbc.queryForObject("SELECT status FROM events WHERE event_id = ?", String.class, id);
    }

    protected void awaitStatus(UUID id, String expected) {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(50))
                .until(() -> expected.equals(status(id)));
    }

    protected static Map<String, Object> order() {
        return Map.of("orderId", "o-1", "customerId", "c-1", "items", java.util.List.of(Map.of("sku", "S1", "qty", 1)), "totalAmount", 25.5);
    }

    protected static Map<String, Object> payment(String mode, Integer failTimes) {
        Map<String, Object> p = new java.util.HashMap<>(Map.of("paymentId", "p-" + UUID.randomUUID(), "orderId", "o-1", "amount", 10, "currency", "USD"));
        if (mode != null) {
            p.put("_simulate", failTimes == null ? Map.of("mode", mode) : Map.of("mode", mode, "failTimes", failTimes));
        }
        return p;
    }
}
