package com.pulsepipe.entity;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "recovery_actions")
public class RecoveryAction {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(name = "playbook_code")
    private String playbookCode;
    @Column(name = "action_type", nullable = false)
    private String actionType;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private ActionMode mode;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private RecoveryActionStatus status;
    @Column(name = "scope_key")
    private String scopeKey;
    @Column(name = "event_id")
    private Long eventDbId;
    @Column(name = "incident_id")
    private Long incidentId;
    private String destination;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(columnDefinition = "jsonb", nullable = false)
    private JsonNode parameters;
    @Column(nullable = false)
    private String reason;
    private String result;
    @Column(name = "affected_count")
    private int affectedCount;
    @Column(name = "triggered_by", nullable = false)
    private String triggeredBy;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();
    @Column(name = "executed_at")
    private Instant executedAt;

    protected RecoveryAction() {
    }

    public RecoveryAction(String playbookCode, String actionType, ActionMode mode, RecoveryActionStatus status,
                          String scopeKey, String destination, JsonNode parameters, String reason, String triggeredBy) {
        this.playbookCode = playbookCode;
        this.actionType = actionType;
        this.mode = mode;
        this.status = status;
        this.scopeKey = scopeKey;
        this.destination = destination;
        this.parameters = parameters;
        this.reason = reason;
        this.triggeredBy = triggeredBy;
    }

    public void complete(RecoveryActionStatus status, String result, int affectedCount) {
        this.status = status;
        this.result = result;
        this.affectedCount = affectedCount;
        this.executedAt = Instant.now();
    }

    public Long getId() { return id; }
    public String getPlaybookCode() { return playbookCode; }
    public String getActionType() { return actionType; }
    public ActionMode getMode() { return mode; }
    public RecoveryActionStatus getStatus() { return status; }
    public String getScopeKey() { return scopeKey; }
    public Long getEventDbId() { return eventDbId; }
    public Long getIncidentId() { return incidentId; }
    public String getDestination() { return destination; }
    public JsonNode getParameters() { return parameters; }
    public String getReason() { return reason; }
    public String getResult() { return result; }
    public int getAffectedCount() { return affectedCount; }
    public String getTriggeredBy() { return triggeredBy; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getExecutedAt() { return executedAt; }
    public void setStatus(RecoveryActionStatus status) { this.status = status; }
    public void setEventDbId(Long eventDbId) { this.eventDbId = eventDbId; }
    public void setIncidentId(Long incidentId) { this.incidentId = incidentId; }
}
