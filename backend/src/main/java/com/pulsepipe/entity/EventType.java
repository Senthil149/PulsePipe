package com.pulsepipe.entity;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "event_types")
public class EventType {
    @Id
    private String code;
    @Column(nullable = false)
    private String description;
    @Column(nullable = false)
    private String destination;
    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "required_fields", columnDefinition = "jsonb", nullable = false)
    private JsonNode requiredFields;
    @Column(name = "max_retries", nullable = false)
    private int maxRetries;
    @Column(name = "default_priority", nullable = false)
    private int defaultPriority;
    private boolean enabled = true;
    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    protected EventType() {
    }

    public EventType(String code, String description, String destination, JsonNode requiredFields, int maxRetries, int defaultPriority) {
        this.code = code;
        this.description = description;
        this.destination = destination;
        this.requiredFields = requiredFields;
        this.maxRetries = maxRetries;
        this.defaultPriority = defaultPriority;
    }

    public String getCode() { return code; }
    public String getDescription() { return description; }
    public String getDestination() { return destination; }
    public JsonNode getRequiredFields() { return requiredFields; }
    public int getMaxRetries() { return maxRetries; }
    public int getDefaultPriority() { return defaultPriority; }
    public boolean isEnabled() { return enabled; }
    public Instant getCreatedAt() { return createdAt; }
    public void setDescription(String description) { this.description = description; }
    public void setDestination(String destination) { this.destination = destination; }
    public void setRequiredFields(JsonNode requiredFields) { this.requiredFields = requiredFields; }
    public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
    public void setDefaultPriority(int defaultPriority) { this.defaultPriority = defaultPriority; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
}
