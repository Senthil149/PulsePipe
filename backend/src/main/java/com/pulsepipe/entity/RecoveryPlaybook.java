package com.pulsepipe.entity;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "recovery_playbooks")
public class RecoveryPlaybook {
    @Id
    private String code;
    @Column(nullable = false)
    private String name;
    @Column(nullable = false)
    private String description;
    @Column(name = "trigger_condition", nullable = false)
    private String triggerCondition;
    @Enumerated(EnumType.STRING)
    @Column(name = "failure_category")
    private FailureCategory failureCategory;
    @Column(name = "eligibility_rule", nullable = false)
    private String eligibilityRule;
    @Column(nullable = false)
    private String action;
    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PlaybookMode mode;
    @Column(name = "max_executions")
    private int maxExecutions;
    @Column(name = "execution_window_seconds")
    private int executionWindowSeconds;
    @Column(name = "cooldown_seconds")
    private int cooldownSeconds;
    @Enumerated(EnumType.STRING)
    @Column(name = "permission_level", nullable = false)
    private PermissionLevel permissionLevel;
    private boolean enabled;
    @Column(name = "updated_at")
    private Instant updatedAt;

    protected RecoveryPlaybook() {
    }

    public String getCode() { return code; }
    public String getName() { return name; }
    public String getDescription() { return description; }
    public String getTriggerCondition() { return triggerCondition; }
    public FailureCategory getFailureCategory() { return failureCategory; }
    public String getEligibilityRule() { return eligibilityRule; }
    public String getAction() { return action; }
    public PlaybookMode getMode() { return mode; }
    public int getMaxExecutions() { return maxExecutions; }
    public int getExecutionWindowSeconds() { return executionWindowSeconds; }
    public int getCooldownSeconds() { return cooldownSeconds; }
    public PermissionLevel getPermissionLevel() { return permissionLevel; }
    public boolean isEnabled() { return enabled; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void setEnabled(boolean enabled) { this.enabled = enabled; this.updatedAt = Instant.now(); }
    public void setMaxExecutions(int maxExecutions) { this.maxExecutions = maxExecutions; this.updatedAt = Instant.now(); }
    public void setCooldownSeconds(int cooldownSeconds) { this.cooldownSeconds = cooldownSeconds; this.updatedAt = Instant.now(); }
    public void setExecutionWindowSeconds(int s) { this.executionWindowSeconds = s; this.updatedAt = Instant.now(); }
}
