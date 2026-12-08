package com.pulsepipe.integration;

import com.pulsepipe.PulsePipeApplication;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Scenario 10 with a real restart: events are accepted while no worker runs (the "old" process is
 * gone, one event was mid-processing when it died), then a brand-new application context starts
 * against the same database and must process all of them.
 */
class RestartRecoveryIntegrationTest extends AbstractIntegrationTest {

    @Test
    void pendingAndInFlightEventsSurviveRestart() {
        workerPool.stop();
        try {
            List<UUID> pending = List.of(submit("ORDER_CREATED", order()), submit("INVENTORY_UPDATED", java.util.Map.of("sku", "S", "quantity", 1)),
                    submit("USER_REGISTERED", java.util.Map.of("userId", "u", "email", "a@b.test")));
            UUID inFlight = submit("ORDER_CREATED", order());
            jdbc.update("""
                    UPDATE events SET status = 'PROCESSING', locked_by = 'worker-from-dead-process', attempt_count = 1,
                           processing_started_at = now(), lease_expires_at = now() + interval '2 seconds'
                     WHERE event_id = ?""", inFlight);

            try (ConfigurableApplicationContext restarted = new SpringApplicationBuilder(PulsePipeApplication.class)
                    .profiles("test")
                    .run("--server.port=0", "--spring.datasource.url=" + jdbcUrl(), "--spring.datasource.username=" + dbUser(),
                            "--spring.datasource.password=" + dbPassword(), "--spring.jmx.enabled=false")) {
                await().atMost(Duration.ofSeconds(30)).until(() ->
                        jdbc.queryForObject("SELECT count(*) FROM events WHERE status = 'PROCESSED'", Integer.class) == 4);
            }
            assertThat(pending).allSatisfy(id -> assertThat(status(id)).isEqualTo("PROCESSED"));
            assertThat(jdbc.queryForObject("SELECT outcome FROM event_attempts a JOIN events e ON e.id = a.event_id "
                    + "WHERE e.event_id = ? AND a.attempt_number = 1", String.class, inFlight)).isEqualTo("LEASE_EXPIRED");
        } finally {
            workerPool.start();
        }
    }
}
