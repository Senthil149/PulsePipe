package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.integration.simulator.FailureMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** The ten acceptance scenarios, run end-to-end against the real workers and PostgreSQL. */
class PipelineScenariosIntegrationTest extends AbstractIntegrationTest {

    @Test
    @DisplayName("S1: a valid event is processed asynchronously")
    void s1_validEventProcessed() {
        UUID id = submit("ORDER_CREATED", order());
        awaitStatus(id, "PROCESSED");
        JsonNode e = event(id);
        assertThat(e.get("attempts")).hasSize(1);
        assertThat(e.get("attempts").get(0).get("attemptType").asText()).isEqualTo("INITIAL");
        assertThat(e.get("attempts").get(0).get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(e.get("event").get("processedAt").isNull()).isFalse();
    }

    @Test
    @DisplayName("S2: a duplicate submission is not processed twice")
    void s2_duplicateNotProcessedTwice() {
        Map<String, Object> body = Map.of("eventType", "ORDER_CREATED", "payload", order(), "idempotencyKey", "s2");
        UUID id = UUID.fromString(call(HttpMethod.POST, "/api/v1/events", "operator", body).getBody().get("eventId").asText());
        awaitStatus(id, "PROCESSED");
        ResponseEntity<JsonNode> again = call(HttpMethod.POST, "/api/v1/events", "operator", body);
        assertThat(again.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(again.getBody().get("status").asText()).isEqualTo("PROCESSED");
        sleep(400);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM event_attempts", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("S3: a temporary failure is retried with backoff and recovers")
    void s3_transientFailureRecovers() {
        UUID id = submit("PAYMENT_COMPLETED", payment("NETWORK_ERROR", 2));
        awaitStatus(id, "PROCESSED");
        JsonNode attempts = event(id).get("attempts");
        assertThat(attempts).hasSize(3);
        assertThat(attempts.get(0).get("failureCode").asText()).isEqualTo("CONNECTION_ERROR");
        assertThat(attempts.get(0).get("failureCategory").asText()).isEqualTo("TRANSIENT");
        assertThat(attempts.get(0).get("recoveryDecision").asText()).contains("NETWORK_TIMEOUT").contains("retry 1/");
        assertThat(attempts.get(1).get("attemptType").asText()).isEqualTo("AUTO_RETRY");
        assertThat(attempts.get(2).get("outcome").asText()).isEqualTo("SUCCESS");
        // backoff: the retry did not start immediately after the failure
        Instant failedAt = Instant.parse(attempts.get(0).get("finishedAt").asText());
        Instant retriedAt = Instant.parse(attempts.get(1).get("startedAt").asText());
        assertThat(Duration.between(failedAt, retriedAt).toMillis()).isGreaterThanOrEqualTo(20);
    }

    @Test
    @DisplayName("S3b: a timeout is classified as transient and retried")
    void s3b_timeoutRetried() {
        UUID id = submit("PAYMENT_COMPLETED", payment("TIMEOUT", 1));
        awaitStatus(id, "PROCESSED");
        assertThat(event(id).get("attempts").get(0).get("failureCode").asText()).isEqualTo("NETWORK_TIMEOUT");
    }

    @Test
    @DisplayName("S4: a permanent validation failure is quarantined without retry")
    void s4_permanentFailureQuarantined() {
        Map<String, Object> invalid = new HashMap<>(order());
        invalid.put("totalAmount", -1);
        UUID id = submit("ORDER_CREATED", invalid);
        awaitStatus(id, "QUARANTINED");
        JsonNode e = event(id);
        assertThat(e.get("attempts")).hasSize(1);
        assertThat(e.get("event").get("failureCode").asText()).isEqualTo("INVALID_PAYLOAD");
        assertThat(e.get("recoveryActions").get(0).get("playbookCode").asText()).isEqualTo("INVALID_PAYLOAD");
        sleep(300);
        assertThat(event(id).get("attempts")).hasSize(1);

        // HTTP 422 from the destination is also permanent
        UUID rejected = submit("PAYMENT_COMPLETED", payment("PERMANENT_REJECTION", null));
        awaitStatus(rejected, "QUARANTINED");
        assertThat(event(rejected).get("event").get("failureCode").asText()).isEqualTo("REJECTED_BY_DESTINATION");
    }

    @Test
    @DisplayName("S5: repeated failures exhaust retries, move to the DLQ and open an incident")
    void s5_repeatedFailureToDlq() {
        UUID id = submit("USER_REGISTERED", Map.of("userId", "u1", "email", "a@b.test",
                "_simulate", Map.of("mode", "SERVER_ERROR")));
        awaitStatus(id, "DEAD_LETTER");
        JsonNode e = event(id);
        int maxRetries = e.get("event").get("maxRetries").asInt();
        assertThat(e.get("attempts")).hasSize(maxRetries + 1);
        assertThat(e.get("attempts").get(maxRetries).get("recoveryDecision").asText()).contains("REPEATED_FAILURE");
        Long incidentId = e.get("recoveryActions").get(0).get("incidentId").asLong();
        assertThat(incidentId).isPositive();
        JsonNode dlq = call(HttpMethod.GET, "/api/v1/dlq", "viewer", null).getBody();
        assertThat(dlq.get("items").get(0).get("eventId").asText()).isEqualTo(id.toString());
    }

    @Test
    @DisplayName("S5b: unknown errors get a bounded retry budget then FAILED")
    void s5b_unknownErrorBounded() {
        UUID id = submit("PAYMENT_COMPLETED", payment("UNKNOWN_ERROR", null));
        awaitStatus(id, "FAILED");
        JsonNode attempts = event(id).get("attempts");
        assertThat(attempts).hasSize(3); // initial + 2 (unknown-max-retries)
        assertThat(attempts.get(0).get("failureCategory").asText()).isEqualTo("UNKNOWN");
    }

    @Test
    @DisplayName("S6 + S7: outage opens the circuit, pauses delivery, then recovery closes it and resumes")
    void s6_s7_circuitBreakerOpensAndRecovers() {
        injections.set("inventory-service", FailureMode.OUTAGE, 100, null, null);
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 8; i++) ids.add(submit("INVENTORY_UPDATED", Map.of("sku", "S" + i, "quantity", i)));

        await().atMost(Duration.ofSeconds(10)).until(() -> "OPEN".equals(circuitState()) || "HALF_OPEN".equals(circuitState()));
        // While unavailable no event can succeed and none is lost
        assertThat(ids).allSatisfy(id -> assertThat(status(id)).isIn("PENDING", "RETRY_SCHEDULED", "PROCESSING"));
        long attemptsWhileOpen = attempts();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM incidents WHERE title LIKE '%circuit open%'", Integer.class)).isEqualTo(1);

        // Paused: while the circuit is OPEN no new requests reach the destination (only half-open probes)
        sleep(500);
        assertThat(attempts() - attemptsWhileOpen).isLessThanOrEqualTo(2 * 2);

        injections.clear("inventory-service"); // destination recovers
        await().atMost(Duration.ofSeconds(20)).until(() -> ids.stream().allMatch(id -> "PROCESSED".equals(status(id))));
        assertThat(circuitState()).isEqualTo("CLOSED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recovery_actions WHERE playbook_code = 'DESTINATION_RECOVERED'", Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM incidents WHERE title LIKE '%circuit open%' AND status = 'RESOLVED'", Integer.class)).isEqualTo(1);
        // Retry budget was not burned while the circuit held the events
        assertThat(jdbc.queryForObject("SELECT count(*) FROM events WHERE status = 'DEAD_LETTER'", Integer.class)).isZero();
    }

    @Test
    @DisplayName("S8: bulk replay requires admin approval and then replays the DLQ")
    void s8_bulkReplayRequiresApproval() {
        UUID id = submit("USER_REGISTERED", Map.of("userId", "u1", "email", "a@b.test",
                "_simulate", Map.of("mode", "OUTAGE", "failTimes", 4)));
        awaitStatus(id, "DEAD_LETTER");

        ResponseEntity<JsonNode> req = call(HttpMethod.POST, "/api/v1/dlq/bulk-replay", "operator",
                Map.of("status", "DEAD_LETTER", "reason", "destination fixed"));
        assertThat(req.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        long approvalId = req.getBody().get("approvalId").asLong();
        sleep(300);
        assertThat(status(id)).isEqualTo("DEAD_LETTER"); // nothing executed yet

        assertThat(call(HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/approve", "operator", Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);
        ResponseEntity<JsonNode> approved = call(HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/approve", "admin", Map.of("comment", "go"));
        assertThat(approved.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(approved.getBody().get("action").get("status").asText()).isEqualTo("COMPLETED");
        assertThat(approved.getBody().get("action").get("affectedCount").asInt()).isEqualTo(1);

        awaitStatus(id, "PROCESSED");
        JsonNode e = event(id);
        assertThat(e.get("event").get("eventId").asText()).isEqualTo(id.toString()); // identity preserved
        assertThat(e.get("event").get("replayCount").asInt()).isEqualTo(1);
        JsonNode last = e.get("attempts").get(e.get("attempts").size() - 1);
        assertThat(last.get("attemptType").asText()).isEqualTo("BULK_REPLAY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action IN ('APPROVAL_REQUESTED','APPROVAL_GRANTED','RECOVERY_EXECUTED')", Integer.class)).isEqualTo(3);
    }

    @Test
    @DisplayName("S8b: the requester cannot approve their own request; rejection executes nothing")
    void s8b_fourEyesAndRejection() {
        UUID id = submit("USER_REGISTERED", Map.of("userId", "u1", "email", "a@b.test", "_simulate", Map.of("mode", "SERVER_ERROR")));
        awaitStatus(id, "DEAD_LETTER");
        long approvalId = call(HttpMethod.POST, "/api/v1/dlq/bulk-replay", "admin", Map.of("eventIds", List.of(id), "reason", "r"))
                .getBody().get("approvalId").asLong();
        ResponseEntity<JsonNode> self = call(HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/approve", "admin", Map.of());
        assertThat(self.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(self.getBody().get("code").asText()).isEqualTo("SELF_APPROVAL_FORBIDDEN");

        assertThat(call(HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/reject", "admin", Map.of()).getStatusCode())
                .isEqualTo(HttpStatus.BAD_REQUEST); // comment required
        assertThat(call(HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/reject", "admin", Map.of("comment", "not yet")).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        sleep(300);
        assertThat(status(id)).isEqualTo("DEAD_LETTER");
    }

    @Test
    @DisplayName("S8c: single-event manual replay keeps identity and records MANUAL attempt types")
    void s8c_manualReplay() {
        Map<String, Object> invalid = new HashMap<>(order());
        invalid.put("items", List.of());
        UUID id = submit("ORDER_CREATED", invalid);
        awaitStatus(id, "QUARANTINED");
        ResponseEntity<JsonNode> r = call(HttpMethod.POST, "/api/v1/dlq/" + id + "/replay", "operator", Map.of("reason", "test"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.OK);
        awaitStatus(id, "QUARANTINED");
        await().atMost(Duration.ofSeconds(5)).until(() -> event(id).get("attempts").size() == 2);
        assertThat(event(id).get("attempts").get(1).get("attemptType").asText()).isEqualTo("REPLAY");
        // processed events cannot be replayed
        UUID ok = submit("ORDER_CREATED", order());
        awaitStatus(ok, "PROCESSED");
        assertThat(call(HttpMethod.POST, "/api/v1/dlq/" + ok + "/replay", "operator", Map.of()).getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("S9: PulsePilot identifies a recurring pattern and gives a grounded recommendation")
    void s9_pulsePilotFindsPattern() {
        List<UUID> ids = new ArrayList<>();
        // Each event fails 4 times; the circuit (threshold 3) deliberately throttles these attempts to
        // two half-open probes per open period, so reaching the DLQ takes several seconds.
        for (int i = 0; i < 3; i++) {
            ids.add(submit("USER_REGISTERED", Map.of("userId", "u" + i, "email", "a@b.test", "_simulate", Map.of("mode", "OUTAGE", "failTimes", 4))));
        }
        await().atMost(Duration.ofSeconds(60)).until(() -> ids.stream().allMatch(id -> "DEAD_LETTER".equals(status(id))));
        jdbc.update("UPDATE circuit_breaker_states SET state = 'CLOSED', consecutive_failures = 0, window_outcomes = '', window_calls = 0, window_failures = 0 WHERE destination = 'notifications-service'");

        JsonNode a = call(HttpMethod.GET, "/api/v1/pulsepilot/analysis?windowMinutes=60", "viewer", null).getBody();
        JsonNode pattern = a.get("patterns").get(0);
        assertThat(pattern.get("destination").asText()).isEqualTo("notifications-service");
        assertThat(pattern.get("failureCode").asText()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(pattern.get("affectedEvents").asInt()).isEqualTo(3);
        assertThat(pattern.get("occurrences").asInt()).isEqualTo(12);
        assertThat(pattern.get("outcomes").get("deadLettered").asInt()).isEqualTo(3);
        assertThat(a.get("suspectedCauses").get(0).get("statement").asText()).contains("notifications-service");

        JsonNode replayRec = null;
        for (JsonNode r : a.get("recommendations")) {
            if ("DLQ_BULK_REPLAY".equals(r.get("playbookCode").asText())) replayRec = r;
        }
        assertThat(replayRec).as("bulk replay recommendation").isNotNull();
        assertThat(replayRec.get("requiresApproval").asBoolean()).isTrue();
        assertThat(replayRec.get("title").asText()).contains("Replay 3 dead-lettered");
        assertThat(a.get("narrative").asText()).contains("SERVICE_UNAVAILABLE");
        assertThat(a.get("narrativeSource").asText()).isEqualTo("DETERMINISTIC_TEMPLATE");
        // PulsePilot never changes state
        assertThat(jdbc.queryForObject("SELECT count(*) FROM recovery_approvals", Integer.class)).isZero();

        long incidentId = jdbc.queryForObject("SELECT id FROM incidents WHERE destination = 'notifications-service' AND title NOT LIKE '%circuit%' LIMIT 1", Long.class);
        JsonNode briefing = call(HttpMethod.GET, "/api/v1/pulsepilot/incidents/" + incidentId, "viewer", null).getBody();
        assertThat(briefing.get("pattern").get("failureCode").asText()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(briefing.get("facts")).isNotEmpty();
    }

    @Test
    @DisplayName("S10: an event stuck in PROCESSING after a crash is recovered, not lost")
    void s10_expiredLeaseRecovered() {
        workerPool.stop();
        UUID id = submit("ORDER_CREATED", order());
        // Simulate a worker that claimed the event and then died mid-processing.
        jdbc.update("""
                UPDATE events SET status = 'PROCESSING', locked_by = 'worker-dead-1', attempt_count = 1,
                       processing_started_at = now() - interval '1 minute', lease_expires_at = now() - interval '1 second'
                 WHERE event_id = ?""", id);
        workerPool.start();
        awaitStatus(id, "PROCESSED");
        JsonNode attempts = event(id).get("attempts");
        assertThat(attempts.get(0).get("outcome").asText()).isEqualTo("LEASE_EXPIRED");
        assertThat(attempts.get(1).get("outcome").asText()).isEqualTo("SUCCESS");
        assertThat(event(id).get("event").get("retryCount").asInt()).isZero(); // crash did not consume a retry
    }

    private String circuitState() {
        return jdbc.queryForObject("SELECT state FROM circuit_breaker_states WHERE destination = 'inventory-service'", String.class);
    }

    private long attempts() {
        return jdbc.queryForObject("SELECT count(*) FROM event_attempts", Long.class);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
