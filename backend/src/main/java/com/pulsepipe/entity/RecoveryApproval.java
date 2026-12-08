package com.pulsepipe.entity;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "recovery_approvals")
public class RecoveryApproval {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;
    @OneToOne(fetch = FetchType.EAGER)
    @JoinColumn(name = "recovery_action_id", nullable = false, unique = true)
    private RecoveryAction action;
    @Column(name = "requested_by", nullable = false)
    private String requestedBy;
    @Column(name = "requested_at", nullable = false)
    private Instant requestedAt = Instant.now();
    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;
    @Enumerated(EnumType.STRING)
    private ApprovalDecision decision;
    @Column(name = "decided_by")
    private String decidedBy;
    @Column(name = "decided_at")
    private Instant decidedAt;
    private String comment;

    protected RecoveryApproval() {
    }

    public RecoveryApproval(RecoveryAction action, String requestedBy, Instant expiresAt) {
        this.action = action;
        this.requestedBy = requestedBy;
        this.expiresAt = expiresAt;
    }

    public void decide(ApprovalDecision decision, String decidedBy, String comment) {
        this.decision = decision;
        this.decidedBy = decidedBy;
        this.decidedAt = Instant.now();
        this.comment = comment;
    }

    public boolean isPending() { return decision == null; }
    public Long getId() { return id; }
    public RecoveryAction getAction() { return action; }
    public String getRequestedBy() { return requestedBy; }
    public Instant getRequestedAt() { return requestedAt; }
    public Instant getExpiresAt() { return expiresAt; }
    public ApprovalDecision getDecision() { return decision; }
    public String getDecidedBy() { return decidedBy; }
    public Instant getDecidedAt() { return decidedAt; }
    public String getComment() { return comment; }
}
