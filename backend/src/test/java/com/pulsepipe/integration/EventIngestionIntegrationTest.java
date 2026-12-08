package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;

class EventIngestionIntegrationTest extends AbstractIntegrationTest {

    @Test
    void acceptedEventIsDurablyStoredBeforeResponse() {
        ResponseEntity<JsonNode> r = call(HttpMethod.POST, "/api/v1/events", "operator",
                Map.of("eventType", "ORDER_CREATED", "payload", order(), "idempotencyKey", "k-1"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        UUID id = UUID.fromString(r.getBody().get("eventId").asText());
        Map<String, Object> row = jdbc.queryForMap("SELECT tenant_id, event_type, destination, payload::text p FROM events WHERE event_id = ?", id);
        assertThat(row.get("destination")).isEqualTo("orders-service");
        assertThat((String) row.get("p")).contains("\"orderId\": \"o-1\"");
    }

    @Test
    void duplicateSubmissionReturnsOriginalAndStoresOnce() {
        Map<String, Object> body = Map.of("eventType", "ORDER_CREATED", "payload", order(), "idempotencyKey", "order-42");
        ResponseEntity<JsonNode> first = call(HttpMethod.POST, "/api/v1/events", "operator", body);
        ResponseEntity<JsonNode> second = call(HttpMethod.POST, "/api/v1/events", "operator", body);
        assertThat(first.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody().get("duplicate").asBoolean()).isTrue();
        assertThat(second.getBody().get("eventId")).isEqualTo(first.getBody().get("eventId"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM events WHERE idempotency_key = 'order-42'", Integer.class)).isEqualTo(1);
    }

    @Test
    void idempotencyHeaderIsHonoured() {
        org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
        h.setBearerAuth(token("operator"));
        h.setContentType(org.springframework.http.MediaType.APPLICATION_JSON);
        h.set("Idempotency-Key", "hdr-1");
        var entity = new org.springframework.http.HttpEntity<>(Map.of("eventType", "ORDER_CREATED", "payload", order()), h);
        assertThat(rest.exchange("/api/v1/events", HttpMethod.POST, entity, JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(rest.exchange("/api/v1/events", HttpMethod.POST, entity, JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void sameKeyDifferentPayloadIsConflict() {
        call(HttpMethod.POST, "/api/v1/events", "operator", Map.of("eventType", "ORDER_CREATED", "payload", order(), "idempotencyKey", "dup"));
        Map<String, Object> other = new HashMap<>(order());
        other.put("totalAmount", 99);
        ResponseEntity<JsonNode> r = call(HttpMethod.POST, "/api/v1/events", "operator", Map.of("eventType", "ORDER_CREATED", "payload", other, "idempotencyKey", "dup"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(r.getBody().get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void concurrentDuplicateSubmissionsCreateExactlyOneEvent() throws Exception {
        token("operator");
        ExecutorService pool = Executors.newFixedThreadPool(10);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ResponseEntity<JsonNode>>> futures = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                return call(HttpMethod.POST, "/api/v1/events", "operator", Map.of("eventType", "ORDER_CREATED", "payload", order(), "idempotencyKey", "race-1"));
            }));
        }
        start.countDown();
        Set<String> ids = new HashSet<>();
        int accepted = 0;
        for (var f : futures) {
            ResponseEntity<JsonNode> r = f.get(30, TimeUnit.SECONDS);
            assertThat(r.getStatusCode().is2xxSuccessful()).isTrue();
            ids.add(r.getBody().get("eventId").asText());
            if (r.getStatusCode() == HttpStatus.ACCEPTED) accepted++;
        }
        pool.shutdown();
        assertThat(accepted).isEqualTo(1);
        assertThat(ids).hasSize(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM events WHERE idempotency_key = 'race-1'", Integer.class)).isEqualTo(1);
    }

    @Test
    void validationErrorsAreDescriptive() {
        ResponseEntity<JsonNode> missing = call(HttpMethod.POST, "/api/v1/events", "operator", Map.of("eventType", "ORDER_CREATED", "payload", Map.of("orderId", "1")));
        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(missing.getBody().get("details").toString()).contains("payload.customerId").contains("payload.totalAmount");

        ResponseEntity<JsonNode> unknown = call(HttpMethod.POST, "/api/v1/events", "operator", Map.of("eventType", "NOT_A_TYPE", "payload", Map.of()));
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
        assertThat(unknown.getBody().get("code").asText()).isEqualTo("UNSUPPORTED_EVENT_TYPE");

        ResponseEntity<JsonNode> badType = call(HttpMethod.POST, "/api/v1/events", "operator", Map.of("eventType", "lower case", "payload", Map.of()));
        assertThat(badType.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<JsonNode> notObject = call(HttpMethod.POST, "/api/v1/events", "operator", Map.of("eventType", "ORDER_CREATED", "payload", List.of(1, 2)));
        assertThat(notObject.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM events", Integer.class)).isZero();
    }

    @Test
    void oversizedPayloadIsRejected() {
        Map<String, Object> big = new HashMap<>(order());
        big.put("blob", "x".repeat(70_000));
        ResponseEntity<JsonNode> r = call(HttpMethod.POST, "/api/v1/events", "operator", Map.of("eventType", "ORDER_CREATED", "payload", big));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE);
    }

    @Test
    void batchReportsPerItemResults() {
        List<Map<String, Object>> events = List.of(
                Map.of("eventType", "ORDER_CREATED", "payload", order(), "idempotencyKey", "b-1"),
                Map.of("eventType", "ORDER_CREATED", "payload", order(), "idempotencyKey", "b-1"),
                Map.of("eventType", "ORDER_CREATED", "payload", Map.of("orderId", "x")),
                Map.of("eventType", "INVENTORY_UPDATED", "payload", Map.of("sku", "S", "quantity", 3)));
        ResponseEntity<JsonNode> r = call(HttpMethod.POST, "/api/v1/events/batch", "operator", Map.of("events", events));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        assertThat(r.getBody().get("accepted").asInt()).isEqualTo(2);
        assertThat(r.getBody().get("duplicates").asInt()).isEqualTo(1);
        assertThat(r.getBody().get("rejected").asInt()).isEqualTo(1);
        assertThat(r.getBody().get("results").get(2).get("errorCode").asText()).isEqualTo("SCHEMA_VALIDATION_FAILED");
    }

    @Test
    void listingSupportsFiltersAndPagination() {
        for (int i = 0; i < 7; i++) submit("INVENTORY_UPDATED", Map.of("sku", "S" + i, "quantity", i));
        submit("ORDER_CREATED", order());
        JsonNode page = call(HttpMethod.GET, "/api/v1/events?eventType=INVENTORY_UPDATED&size=5&page=1", "viewer", null).getBody();
        assertThat(page.get("totalItems").asInt()).isEqualTo(7);
        assertThat(page.get("items").size()).isEqualTo(2);
        assertThat(page.get("totalPages").asInt()).isEqualTo(2);
    }
}
