package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.service.ApprovalService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ApprovalLifecycleIntegrationTest extends AbstractIntegrationTest {
    @Autowired ApprovalService approvals;

    @Test
    void expiredRequestsCannotBeApprovedAndAreMarkedExpired() {
        ResponseEntity<JsonNode> r = call(HttpMethod.PUT, "/api/v1/recovery/playbooks/DESTINATION_RECOVERED", "operator",
                Map.of("cooldownSeconds", 5, "reason", "faster resume"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.ACCEPTED);
        long id = r.getBody().get("approvalId").asLong();
        jdbc.update("UPDATE recovery_approvals SET expires_at = now() - interval '1 minute' WHERE id = ?", id);

        ResponseEntity<JsonNode> late = call(HttpMethod.POST, "/api/v1/approvals/" + id + "/approve", "admin", Map.of());
        assertThat(late.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(late.getBody().get("code").asText()).isEqualTo("APPROVAL_EXPIRED");
        assertThat(jdbc.queryForObject("SELECT decision FROM recovery_approvals WHERE id = ?", String.class, id)).isEqualTo("EXPIRED");
        assertThat(jdbc.queryForObject("SELECT cooldown_seconds FROM recovery_playbooks WHERE code = 'DESTINATION_RECOVERED'", Integer.class)).isEqualTo(30);
    }

    @Test
    void schedulerExpiresOverdueRequests() {
        long id = call(HttpMethod.PUT, "/api/v1/recovery/playbooks/NETWORK_TIMEOUT", "operator", Map.of("enabled", false, "reason", "x"))
                .getBody().get("approvalId").asLong();
        jdbc.update("UPDATE recovery_approvals SET expires_at = now() - interval '1 second' WHERE id = ?", id);
        assertThat(approvals.expireOverdue()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM recovery_actions a JOIN recovery_approvals p ON p.recovery_action_id = a.id WHERE p.id = ?",
                String.class, id)).isEqualTo("EXPIRED");
    }

    @Test
    void approvedPolicyChangeIsAppliedAndChangesBehaviour() {
        long id = call(HttpMethod.PUT, "/api/v1/recovery/playbooks/NETWORK_TIMEOUT", "operator", Map.of("enabled", false, "reason", "experiment"))
                .getBody().get("approvalId").asLong();
        assertThat(jdbc.queryForObject("SELECT enabled FROM recovery_playbooks WHERE code = 'NETWORK_TIMEOUT'", Boolean.class)).isTrue();
        assertThat(call(HttpMethod.POST, "/api/v1/approvals/" + id + "/approve", "admin", Map.of()).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(jdbc.queryForObject("SELECT enabled FROM recovery_playbooks WHERE code = 'NETWORK_TIMEOUT'", Boolean.class)).isFalse();

        // With automatic retries disabled, a transient failure goes straight to the DLQ.
        var eventId = submit("PAYMENT_COMPLETED", payment("NETWORK_ERROR", 1));
        awaitStatus(eventId, "DEAD_LETTER");
        assertThat(event(eventId).get("attempts")).hasSize(1);
    }

    @Test
    void viewerSeesPendingApprovalsButCannotDecide() {
        call(HttpMethod.PUT, "/api/v1/recovery/playbooks/DESTINATION_RECOVERED", "operator", Map.of("cooldownSeconds", 5, "reason", "r"));
        JsonNode pending = call(HttpMethod.GET, "/api/v1/approvals/pending", "viewer", null).getBody();
        assertThat(pending).hasSize(1);
        assertThat(pending.get(0).get("action").get("parameters").get("changes").get("cooldownSeconds").asInt()).isEqualTo(5);
        assertThat(call(HttpMethod.POST, "/api/v1/approvals/" + pending.get(0).get("id").asLong() + "/reject", "viewer",
                Map.of("comment", "no")).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void preExpiredBySchedulerStillReturnsApprovalExpiredOnApproveAndReject() {
        long approveId = call(HttpMethod.PUT, "/api/v1/recovery/playbooks/DESTINATION_RECOVERED", "operator",
                Map.of("cooldownSeconds", 6, "reason", "scheduler-race-approve"))
                .getBody().get("approvalId").asLong();
        long rejectId = call(HttpMethod.PUT, "/api/v1/recovery/playbooks/NETWORK_TIMEOUT", "operator",
                Map.of("enabled", false, "reason", "scheduler-race-reject"))
                .getBody().get("approvalId").asLong();

        jdbc.update("UPDATE recovery_approvals SET expires_at = now() - interval '1 minute' WHERE id IN (?, ?)",
                approveId, rejectId);
        assertThat(approvals.expireOverdue()).isEqualTo(2);

        ResponseEntity<JsonNode> lateApprove = call(HttpMethod.POST, "/api/v1/approvals/" + approveId + "/approve",
                "admin", Map.of());
        assertThat(lateApprove.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(lateApprove.getBody().get("code").asText()).isEqualTo("APPROVAL_EXPIRED");

        ResponseEntity<JsonNode> lateReject = call(HttpMethod.POST, "/api/v1/approvals/" + rejectId + "/reject",
                "admin", Map.of("comment", "too late"));
        assertThat(lateReject.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(lateReject.getBody().get("code").asText()).isEqualTo("APPROVAL_EXPIRED");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM audit_logs WHERE action = 'APPROVAL_EXPIRED' AND entity_id IN (?, ?)",
                Integer.class, String.valueOf(approveId), String.valueOf(rejectId))).isEqualTo(2);
    }
}
