package com.pulsepipe.entity;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.util.Jsons;
import jakarta.persistence.*;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;

@Entity
@Table(name = "destinations")
public class Destination {
    @Id
    @Column(length = 64)
    private String code;

    @Column(nullable = false, length = 100)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private DestinationMode mode = DestinationMode.SIMULATED;

    @Column(name = "endpoint_url")
    private String endpointUrl;

    @Column(name = "timeout_ms", nullable = false)
    private int timeoutMs = 5000;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "custom_headers", columnDefinition = "jsonb", nullable = false)
    private JsonNode customHeaders = Jsons.object();

    @Column(nullable = false)
    private boolean enabled = true;

    @Column(name = "signing_secret_enc")
    private String signingSecretEnc;

    @Column(name = "secret_prefix", length = 16)
    private String secretPrefix;

    @Column(name = "previous_secret_enc")
    private String previousSecretEnc;

    @Column(name = "previous_secret_expires_at")
    private Instant previousSecretExpiresAt;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    @Column(name = "updated_by", length = 64)
    private String updatedBy;

    @Version
    @Column(nullable = false)
    private long version;

    protected Destination() {
    }

    public Destination(String code, String name, DestinationMode mode) {
        this.code = code;
        this.name = name;
        this.mode = mode == null ? DestinationMode.SIMULATED : mode;
    }

    public String getCode() { return code; }
    public String getName() { return name; }
    public DestinationMode getMode() { return mode; }
    public String getEndpointUrl() { return endpointUrl; }
    public int getTimeoutMs() { return timeoutMs; }
    public JsonNode getCustomHeaders() { return customHeaders; }
    public boolean isEnabled() { return enabled; }
    public String getSigningSecretEnc() { return signingSecretEnc; }
    public String getSecretPrefix() { return secretPrefix; }
    public String getPreviousSecretEnc() { return previousSecretEnc; }
    public Instant getPreviousSecretExpiresAt() { return previousSecretExpiresAt; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }
    public String getUpdatedBy() { return updatedBy; }
    public long getVersion() { return version; }

    public void setName(String name) { this.name = name; }
    public void setMode(DestinationMode mode) { this.mode = mode; }
    public void setEndpointUrl(String endpointUrl) { this.endpointUrl = endpointUrl; }
    public void setTimeoutMs(int timeoutMs) { this.timeoutMs = timeoutMs; }
    public void setCustomHeaders(JsonNode customHeaders) { this.customHeaders = customHeaders == null ? Jsons.object() : customHeaders; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public void setSigningSecretEnc(String signingSecretEnc) { this.signingSecretEnc = signingSecretEnc; }
    public void setSecretPrefix(String secretPrefix) { this.secretPrefix = secretPrefix; }
    public void setPreviousSecretEnc(String previousSecretEnc) { this.previousSecretEnc = previousSecretEnc; }
    public void setPreviousSecretExpiresAt(Instant previousSecretExpiresAt) { this.previousSecretExpiresAt = previousSecretExpiresAt; }
    public void setUpdatedAt(Instant updatedAt) { this.updatedAt = updatedAt; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
}
