package com.pulsepipe.dto;

import com.pulsepipe.entity.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class Mappers {
    private Mappers() {
    }

    private static String name(Enum<?> e) {
        return e == null ? null : e.name();
    }

    public static EventDtos.EventSummary summary(Event e) {
        return new EventDtos.EventSummary(e.getEventId(), e.getTenantId(), e.getEventType(), e.getStatus().name(),
                e.getDestination(), e.getPriority(), e.getRetryCount(), e.getMaxRetries(), e.getAttemptCount(),
                e.getReplayCount(), name(e.getFailureCategory()), name(e.getFailureCode()), e.getLastError(),
                e.getSource(), e.getCreatedAt(), e.getUpdatedAt(), e.getProcessedAt(), e.getNextRetryAt(),
                e.getLastReplayedAt(), e.getLastReplayedBy());
    }

    public static EventDtos.AttemptDto attempt(EventAttempt a) {
        return new EventDtos.AttemptDto(a.getAttemptNumber(), a.getAttemptType().name(), a.getWorkerId(),
                a.getStartedAt(), a.getFinishedAt(), a.getDurationMs(), a.getOutcome().name(),
                name(a.getFailureCategory()), name(a.getFailureCode()), a.getErrorMessage(),
                a.getClassificationReason(), a.getRecoveryDecision());
    }

    public static EventDtos.EventDetail detail(Event e, List<EventAttempt> attempts, List<RecoveryAction> actions) {
        return new EventDtos.EventDetail(summary(e), e.getPayload(), e.getIdempotencyKey(), e.getPayloadHash(),
                e.getProcessingStartedAt(), e.getLockedBy(), e.getLeaseExpiresAt(),
                attempts.stream().map(Mappers::attempt).toList(),
                actions.stream().map(Mappers::action).toList());
    }

    public static RecoveryDtos.RecoveryActionDto action(RecoveryAction a) {
        return new RecoveryDtos.RecoveryActionDto(a.getId(), a.getPlaybookCode(), a.getActionType(), a.getMode().name(),
                a.getStatus().name(), a.getScopeKey(), a.getDestination(), a.getParameters(), a.getReason(),
                a.getResult(), a.getAffectedCount(), a.getTriggeredBy(), a.getCreatedAt(), a.getExecutedAt(),
                a.getIncidentId());
    }

    public static RecoveryDtos.ApprovalDto approval(RecoveryApproval a) {
        return new RecoveryDtos.ApprovalDto(a.getId(), a.getRequestedBy(), a.getRequestedAt(), a.getExpiresAt(),
                a.getDecision() == null ? "PENDING" : a.getDecision().name(), a.getDecidedBy(), a.getDecidedAt(),
                a.getComment(), action(a.getAction()));
    }

    public static RecoveryDtos.PlaybookDto playbook(RecoveryPlaybook p, long executions) {
        return new RecoveryDtos.PlaybookDto(p.getCode(), p.getName(), p.getDescription(), p.getTriggerCondition(),
                name(p.getFailureCategory()), p.getEligibilityRule(), p.getAction(), p.getMode().name(),
                p.getMaxExecutions(), p.getExecutionWindowSeconds(), p.getCooldownSeconds(),
                p.getPermissionLevel().name(), p.isEnabled(), p.getUpdatedAt(), executions);
    }

    public static OpsDtos.IncidentDto incident(Incident i) {
        return new OpsDtos.IncidentDto(i.getId(), i.getTitle(), i.getStatus().name(), i.getSeverity().name(),
                i.getDestination(), i.getEventType(), i.getFailureCode(), i.getSummary(), i.getOccurrences(),
                i.getFirstSeenAt(), i.getLastSeenAt(), i.getAcknowledgedBy(), i.getResolvedAt(), i.getResolutionNote());
    }

    public static OpsDtos.AuditDto audit(AuditLog a) {
        return new OpsDtos.AuditDto(a.getId(), a.getActor(), a.getAction(), a.getEntityType(), a.getEntityId(),
                a.getDetails(), a.getCreatedAt());
    }

    public static OpsDtos.ApiKeyDto apiKey(ApiKey k) {
        return new OpsDtos.ApiKeyDto(k.getId(), k.getName(), k.getKeyPrefix(), k.getTenantId(),
                k.getCreatedBy() == null ? null : k.getCreatedBy().getUsername(), k.getCreatedAt(),
                k.getLastUsedAt(), k.getRevokedAt());
    }

    public static DestinationDtos.DestinationDto destination(Destination d) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (d.getCustomHeaders() != null && d.getCustomHeaders().isObject()) {
            d.getCustomHeaders().properties().forEach(entry -> {
                if (entry.getValue() != null && entry.getValue().isValueNode()) {
                    headers.put(entry.getKey(), entry.getValue().asText(""));
                }
            });
        }
        return new DestinationDtos.DestinationDto(
                d.getCode(),
                d.getName(),
                d.getMode(),
                d.getEndpointUrl(),
                d.getTimeoutMs(),
                Map.copyOf(headers),
                d.isEnabled(),
                d.getSigningSecretEnc() != null && !d.getSigningSecretEnc().isBlank(),
                d.getSecretPrefix(),
                d.getPreviousSecretEnc() != null && !d.getPreviousSecretEnc().isBlank(),
                d.getPreviousSecretExpiresAt(),
                d.getCreatedAt(),
                d.getUpdatedAt(),
                d.getUpdatedBy());
    }
}
