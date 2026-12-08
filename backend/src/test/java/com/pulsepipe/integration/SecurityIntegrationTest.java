package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SecurityIntegrationTest extends AbstractIntegrationTest {

    @Test
    void loginIssuesJwtAndRejectsBadPassword() {
        ResponseEntity<JsonNode> ok = rest.postForEntity("/api/v1/auth/login", Map.of("username", "admin", "password", "test-admin-pw"), JsonNode.class);
        assertThat(ok.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ok.getBody().get("role").asText()).isEqualTo("ADMIN");
        assertThat(ok.getBody().get("token").asText()).contains(".");

        ResponseEntity<JsonNode> bad = rest.postForEntity("/api/v1/auth/login", Map.of("username", "admin", "password", "wrong"), JsonNode.class);
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(bad.getBody().get("code").asText()).isEqualTo("INVALID_CREDENTIALS");
        Integer failures = jdbc.queryForObject("SELECT count(*) FROM audit_logs WHERE action = 'LOGIN_FAILED'", Integer.class);
        assertThat(failures).isEqualTo(1);
    }

    @Test
    void protectedEndpointsRequireAuthentication() {
        assertThat(rest.getForEntity("/api/v1/events", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.getForEntity("/api/v1/analytics/overview", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(rest.getForEntity("/actuator/health", JsonNode.class).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void tamperedTokenIsRejected() {
        String token = token("viewer");
        org.springframework.http.HttpHeaders h = new org.springframework.http.HttpHeaders();
        h.setBearerAuth(token.substring(0, token.length() - 3) + "abc");
        var r = rest.exchange("/api/v1/events", HttpMethod.GET, new org.springframework.http.HttpEntity<>(h), JsonNode.class);
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void roleBasedAccessControl() {
        // viewer: read yes, write no
        assertThat(call(HttpMethod.GET, "/api/v1/events", "viewer", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(call(HttpMethod.POST, "/api/v1/events", "viewer", Map.of("eventType", "ORDER_CREATED", "payload", order()))
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // operator: cannot manage API keys or approve
        assertThat(call(HttpMethod.GET, "/api/v1/api-keys", "operator", null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(call(HttpMethod.POST, "/api/v1/approvals/1/approve", "operator", Map.of()).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        // admin inherits everything
        assertThat(call(HttpMethod.GET, "/api/v1/api-keys", "admin", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(call(HttpMethod.GET, "/api/v1/audit", "admin", null).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void apiKeyLifecycleAndTenantIsolation() {
        ResponseEntity<JsonNode> created = call(HttpMethod.POST, "/api/v1/api-keys", "admin", Map.of("name", "shop", "tenantId", "acme"));
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String key = created.getBody().get("plaintextKey").asText();
        long id = created.getBody().get("key").get("id").asLong();
        // Only a hash is stored
        String stored = jdbc.queryForObject("SELECT key_hash FROM api_keys WHERE id = ?", String.class, id);
        assertThat(stored).doesNotContain(key.split("_")[2]).hasSize(64);

        ResponseEntity<JsonNode> accepted = withApiKey(HttpMethod.POST, "/api/v1/events", key, Map.of("eventType", "ORDER_CREATED", "payload", order()));
        assertThat(accepted.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        submit("ORDER_CREATED", order()); // dashboard user, tenant "default"

        JsonNode listed = withApiKey(HttpMethod.GET, "/api/v1/events", key, null).getBody();
        assertThat(listed.get("totalItems").asLong()).isEqualTo(1);
        assertThat(listed.get("items").get(0).get("tenantId").asText()).isEqualTo("acme");
        // API keys cannot reach operational endpoints
        assertThat(withApiKey(HttpMethod.GET, "/api/v1/incidents", key, null).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        assertThat(call(HttpMethod.DELETE, "/api/v1/api-keys/" + id, "admin", null).getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        assertThat(withApiKey(HttpMethod.POST, "/api/v1/events", key, Map.of("eventType", "ORDER_CREATED", "payload", order()))
                .getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void errorsDoNotLeakInternals() {
        ResponseEntity<JsonNode> r = call(HttpMethod.POST, "/api/v1/events", "operator", "{not json");
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(r.getBody().toString()).doesNotContain("Exception").doesNotContain("at com.");
    }
}
