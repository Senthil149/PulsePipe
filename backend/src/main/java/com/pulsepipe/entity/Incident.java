package com.pulsepipe.entity;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "incidents")
public class Incident {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @Column(nullable = false)
    private String fingerprint;
    @Column(nullable = false)
    private String title;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private IncidentStatus status;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Severity severity;
    private String destination;
    @Column(name = "event_type")
    private String eventType;
    @Column(name = "failure_code")
    private String failureCode;
    @Column(nullable = false)
    private String summary;
    private int occurrences;
    @Column(name = "first_seen_at")
    private Instant firstSeenAt;
    @Column(name = "last_seen_at")
    private Instant lastSeenAt;
    @Column(name = "acknowledged_by")
    private String acknowledgedBy;
    @Column(name = "resolved_at")
    private Instant resolvedAt;
    @Column(name = "resolution_note")
    private String resolutionNote;

    protected Incident() {
    }

    public Long getId() { return id; }
    public String getFingerprint() { return fingerprint; }
    public String getTitle() { return title; }
    public IncidentStatus getStatus() { return status; }
    public Severity getSeverity() { return severity; }
    public String getDestination() { return destination; }
    public String getEventType() { return eventType; }
    public String getFailureCode() { return failureCode; }
    public String getSummary() { return summary; }
    public int getOccurrences() { return occurrences; }
    public Instant getFirstSeenAt() { return firstSeenAt; }
    public Instant getLastSeenAt() { return lastSeenAt; }
    public String getAcknowledgedBy() { return acknowledgedBy; }
    public Instant getResolvedAt() { return resolvedAt; }
    public String getResolutionNote() { return resolutionNote; }

    public void acknowledge(String by) {
        this.status = IncidentStatus.ACKNOWLEDGED;
        this.acknowledgedBy = by;
    }

    public void resolve(String note) {
        this.status = IncidentStatus.RESOLVED;
        this.resolvedAt = Instant.now();
        this.resolutionNote = note;
    }
}
