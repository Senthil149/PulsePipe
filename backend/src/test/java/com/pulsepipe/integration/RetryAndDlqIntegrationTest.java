package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.entity.AttemptType;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.repository.EventStateRepository;
import com.pulsepipe.worker.ClaimedEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class RetryAndDlqIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    EventStateRepository state;

    @Test
    @DisplayName("Successful delivery creates one INITIAL SUCCESS attempt and sets processedAt")
    void successfulDeliveryRecordsInitialAttemptAndProcessedTimestamp() {
        UUID id = submit("ORDER_CREATED", order());
        awaitStatus(id, "PROCESSED");

        JsonNode detail = event(id);
        JsonNode ev = detail.get("event");
        assertThat(ev.get("retryCount").asInt()).isZero();
        assertThat(ev.get("attemptCount").asInt()).isEqualTo(1);
        assertThat(ev.get("replayCount").asInt()).isZero();
        assertThat(ev.get("processedAt").isNull()).isFalse();
        assertThat(ev.get("lastReplayedAt").isNull()).isTrue();
        assertThat(detail.get("attempts")).hasSize(1);
        assertThat(detail.get("attempts").get(0).get("attemptType").asText()).isEqualTo("INITIAL");
        assertThat(detail.get("attempts").get(0).get("outcome").asText()).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("Transient failures retry with backoff and preserve full attempt history")
    void transientFailuresRetryWithBackoffAndPreserveHistory() {
        UUID id = submit("PAYMENT_COMPLETED", payment("SERVER_ERROR", 2));
        awaitStatus(id, "PROCESSED");

        JsonNode detail = event(id);
        assertThat(detail.get("event").get("retryCount").asInt()).isEqualTo(2);
        assertThat(detail.get("event").get("attemptCount").asInt()).isEqualTo(3);

        JsonNode attempts = detail.get("attempts");
        assertThat(attempts).hasSize(3);
        assertThat(attempts.get(0).get("attemptNumber").asInt()).isEqualTo(1);
        assertThat(attempts.get(0).get("attemptType").asText()).isEqualTo("INITIAL");
        assertThat(attempts.get(0).get("outcome").asText()).isEqualTo("FAILURE");
        assertThat(attempts.get(0).get("failureCode").asText()).isEqualTo("SERVER_ERROR");

        assertThat(attempts.get(1).get("attemptNumber").asInt()).isEqualTo(2);
        assertThat(attempts.get(1).get("attemptType").asText()).isEqualTo("AUTO_RETRY");
        assertThat(attempts.get(1).get("outcome").asText()).isEqualTo("FAILURE");

        assertThat(attempts.get(2).get("attemptNumber").asInt()).isEqualTo(3);
        assertThat(attempts.get(2).get("attemptType").asText()).isEqualTo("AUTO_RETRY");
        assertThat(attempts.get(2).get("outcome").asText()).isEqualTo("SUCCESS");

        Instant firstFailed = Instant.parse(attempts.get(0).get("finishedAt").asText());
        Instant secondStarted = Instant.parse(attempts.get(1).get("startedAt").asText());
        assertThat(Duration.between(firstFailed, secondStarted).toMillis()).isGreaterThanOrEqualTo(20);
    }

    @Test
    @DisplayName("Permanent failures quarantine after 1 attempt without retrying or tripping the circuit")
    void permanentFailuresQuarantineWithoutRetryAndDoNotTripCircuit() {
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            ids.add(submit("PAYMENT_COMPLETED", payment("PERMANENT_REJECTION", null)));
        }
        for (UUID id : ids) {
            awaitStatus(id, "QUARANTINED");
            JsonNode detail = event(id);
            assertThat(detail.get("attempts")).hasSize(1);
            assertThat(detail.get("event").get("retryCount").asInt()).isZero();
            assertThat(detail.get("event").get("failureCategory").asText()).isEqualTo("PERMANENT");
        }
        assertThat(jdbc.queryForObject(
                "SELECT state FROM circuit_breaker_states WHERE destination = 'payments-gateway'", String.class))
                .isEqualTo("CLOSED");
    }

    @Test
    @DisplayName("Retry exhaustion moves events to DEAD_LETTER and preserves all failed attempts")
    void retryExhaustionEntersDlqWithCompleteAttemptHistoryAndIncident() {
        UUID id = submit("USER_REGISTERED", Map.of(
                "userId", "u-dlq",
                "email", "dlq@example.test",
                "_simulate", Map.of("mode", "SERVER_ERROR")));
        awaitStatus(id, "DEAD_LETTER");

        JsonNode detail = event(id);
        int maxRetries = detail.get("event").get("maxRetries").asInt();
        assertThat(detail.get("event").get("retryCount").asInt()).isEqualTo(maxRetries);
        assertThat(detail.get("event").get("attemptCount").asInt()).isEqualTo(maxRetries + 1);
        assertThat(detail.get("attempts")).hasSize(maxRetries + 1);
        assertThat(detail.get("recoveryActions")).isNotEmpty();
        assertThat(detail.get("recoveryActions").get(0).get("actionType").asText()).isEqualTo("MOVE_TO_DLQ");

        JsonNode dlq = call(HttpMethod.GET, "/api/v1/dlq?status=DEAD_LETTER", "viewer", null).getBody();
        assertThat(dlq.get("items").toString()).contains(id.toString());
    }

    @Test
    @DisplayName("Single DLQ replay records timestamps, preserves history, and blocks duplicate replay")
    void singleDlqReplayPreservesHistoryRecordsTimestampAndPreventsDuplicateReplay() {
        UUID id = submit("USER_REGISTERED", Map.of(
                "userId", "u-replay",
                "email", "replay@example.test",
                "_simulate", Map.of("mode", "SERVER_ERROR", "failTimes", 4)));
        awaitStatus(id, "DEAD_LETTER");

        workerPool.stop();
        try {
            ResponseEntity<JsonNode> firstReplay = call(HttpMethod.POST, "/api/v1/dlq/" + id + "/replay", "operator",
                    Map.of("reason", "Fix applied"));
            assertThat(firstReplay.getStatusCode()).isEqualTo(HttpStatus.OK);

            // Replaying again while PENDING is rejected.
            ResponseEntity<JsonNode> duplicateWhilePending = call(HttpMethod.POST, "/api/v1/dlq/" + id + "/replay", "operator",
                    Map.of("reason", "Accidental double click"));
            assertThat(duplicateWhilePending.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(duplicateWhilePending.getBody().get("code").asText()).isEqualTo("NOT_RETRYABLE");
        } finally {
            workerPool.start();
        }

        awaitStatus(id, "PROCESSED");
        JsonNode detail = event(id);
        JsonNode ev = detail.get("event");
        assertThat(ev.get("replayCount").asInt()).isEqualTo(1);
        assertThat(ev.get("lastReplayedAt").isNull()).isFalse();
        assertThat(ev.get("lastReplayedBy").asText()).isEqualTo("operator");
        assertThat(detail.get("attempts")).hasSize(5); // 4 failures + 1 REPLAY success
        assertThat(detail.get("attempts").get(4).get("attemptType").asText()).isEqualTo("REPLAY");
        assertThat(detail.get("attempts").get(4).get("outcome").asText()).isEqualTo("SUCCESS");

        // Replaying a PROCESSED event is also rejected.
        ResponseEntity<JsonNode> afterSuccess = call(HttpMethod.POST, "/api/v1/dlq/" + id + "/replay", "operator", Map.of());
        assertThat(afterSuccess.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
    }

    @Test
    @DisplayName("Concurrent single replay calls allow exactly one winner")
    void concurrentSingleReplaysAllowOnlyOneWinner() throws Exception {
        UUID id = submit("USER_REGISTERED", Map.of(
                "userId", "u-race",
                "email", "race@example.test",
                "_simulate", Map.of("mode", "SERVER_ERROR", "failTimes", 4)));
        awaitStatus(id, "DEAD_LETTER");

        workerPool.stop();
        try {
            token("operator");
            int callers = 6;
            ExecutorService pool = Executors.newFixedThreadPool(callers);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return call(HttpMethod.POST, "/api/v1/dlq/" + id + "/replay", "operator", Map.of("reason", "race"));
                }));
            }
            start.countDown();
            int ok = 0;
            int conflicts = 0;
            for (Future<ResponseEntity<JsonNode>> f : futures) {
                HttpStatus code = (HttpStatus) f.get(15, TimeUnit.SECONDS).getStatusCode();
                if (code == HttpStatus.OK) ok++;
                else if (code == HttpStatus.CONFLICT) conflicts++;
            }
            pool.shutdown();
            assertThat(ok).isEqualTo(1);
            assertThat(conflicts).isEqualTo(callers - 1);
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("Bulk replay prevents duplicate pending approvals and appears in event recovery history")
    void bulkReplayPreventsDuplicatePendingRequestsAndAppearsInEventDetailHistory() {
        UUID id = submit("USER_REGISTERED", Map.of(
                "userId", "u-bulk",
                "email", "bulk@example.test",
                "_simulate", Map.of("mode", "OUTAGE", "failTimes", 4)));
        awaitStatus(id, "DEAD_LETTER");

        ResponseEntity<JsonNode> req1 = call(HttpMethod.POST, "/api/v1/dlq/bulk-replay", "operator",
                Map.of("status", "DEAD_LETTER", "reason", "Service restored"));
        assertThat(req1.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        long approvalId = req1.getBody().get("approvalId").asLong();

        // Duplicate bulk replay request covering the same event is blocked while pending.
        ResponseEntity<JsonNode> req2 = call(HttpMethod.POST, "/api/v1/dlq/bulk-replay", "operator",
                Map.of("eventIds", List.of(id), "reason", "Duplicate request"));
        assertThat(req2.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(req2.getBody().get("code").asText()).isEqualTo("DUPLICATE_REPLAY_REQUEST");

        // Single replay is also blocked while a bulk replay approval is pending for this event.
        ResponseEntity<JsonNode> singleWhilePending = call(HttpMethod.POST, "/api/v1/dlq/" + id + "/replay", "operator",
                Map.of("reason", "Bypass"));
        assertThat(singleWhilePending.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(singleWhilePending.getBody().get("code").asText()).isEqualTo("REPLAY_ALREADY_PENDING");

        ResponseEntity<JsonNode> approved = call(HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/approve",
                "admin", Map.of("comment", "Approved"));
        assertThat(approved.getStatusCode()).isEqualTo(HttpStatus.OK);
        awaitStatus(id, "PROCESSED");

        JsonNode detail = event(id);
        assertThat(detail.get("event").get("replayCount").asInt()).isEqualTo(1);
        assertThat(detail.get("event").get("lastReplayedAt").isNull()).isFalse();
        assertThat(detail.get("event").get("lastReplayedBy").asText()).isEqualTo("admin");
        assertThat(detail.get("recoveryActions").toString()).contains("BULK_REPLAY");
    }

    @Test
    @DisplayName("Release honors deferral delay without losing nextAttemptType")
    void releaseWithDelayHonorsDeferralAndPreservesNextAttemptType() {
        workerPool.stop();
        try {
            UUID id = submit("ORDER_CREATED", order());
            ClaimedEvent claimed = state.claim("test-worker", 1, 30).get(0);
            assertThat(claimed.eventId()).isEqualTo(id);

            assertThat(state.release(claimed.id(), "test-worker", 5000)).isTrue();
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT status, attempt_count, next_attempt_type, next_retry_at > now() AS future_retry FROM events WHERE id = ?",
                    claimed.id());
            assertThat(row.get("status")).isEqualTo("RETRY_SCHEDULED");
            assertThat(((Number) row.get("attempt_count")).intValue()).isZero();
            assertThat(row.get("next_attempt_type")).isEqualTo("INITIAL");
            assertThat(row.get("future_retry")).isEqualTo(Boolean.TRUE);
            assertThat(state.claim("test-worker", 1, 30)).isEmpty();

            // Zero-delay release on retryCount = 0 returns to PENDING immediately.
            jdbc.update("UPDATE events SET next_retry_at = now() - interval '1 second' WHERE id = ?", claimed.id());
            ClaimedEvent reclaimed = state.claim("test-worker", 1, 30).get(0);
            assertThat(state.release(reclaimed.id(), "test-worker", 0)).isTrue();
            assertThat(status(id)).isEqualTo("PENDING");
            assertThat(state.requeue(List.of(claimed.id()), EventStatus.REPLAYABLE, AttemptType.REPLAY, "tester")).isEmpty();
        } finally {
            workerPool.start();
        }
    }

    @Test
    @DisplayName("Competing workers claim and process due retries without duplicate execution")
    void concurrentWorkersNeverProcessDueRetriesTwice() throws Exception {
        workerPool.stop();
        try {
            List<UUID> ids = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                ids.add(submit("ORDER_CREATED", order()));
            }
            jdbc.update("""
                    UPDATE events SET status = 'RETRY_SCHEDULED', retry_count = 1, attempt_count = 1,
                           next_attempt_type = 'AUTO_RETRY', next_retry_at = now() - interval '1 second'""");

            workerPool.start();
            await().atMost(Duration.ofSeconds(15)).until(() -> ids.stream().allMatch(id -> "PROCESSED".equals(status(id))));

            Integer attempts = jdbc.queryForObject("SELECT count(*) FROM event_attempts", Integer.class);
            assertThat(attempts).isEqualTo(20);
        } finally {
            workerPool.start();
        }
    }
}
