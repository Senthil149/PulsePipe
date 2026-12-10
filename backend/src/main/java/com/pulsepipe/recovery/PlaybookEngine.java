package com.pulsepipe.recovery;

import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.EventStatus;
import com.pulsepipe.entity.RecoveryActionStatus;
import com.pulsepipe.entity.RecoveryPlaybook;
import com.pulsepipe.repository.RecoveryActionRepository;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Optional;

/**
 * Deterministic rule engine that maps a classified failure to a recovery decision. Every branch
 * names the playbook that produced it so the decision is explainable and auditable. No model or
 * heuristic output can reach this code path.
 */
@Component
public class PlaybookEngine {
    private static final EnumSet<RecoveryActionStatus> COUNTED =
            EnumSet.of(RecoveryActionStatus.COMPLETED, RecoveryActionStatus.EXECUTING, RecoveryActionStatus.APPROVED);

    private final PlaybookRegistry registry;
    private final RetryPolicy retryPolicy;
    private final PulsePipeProperties props;
    private final RecoveryActionRepository actions;

    public PlaybookEngine(PlaybookRegistry registry, RetryPolicy retryPolicy, PulsePipeProperties props,
                          RecoveryActionRepository actions) {
        this.registry = registry;
        this.retryPolicy = retryPolicy;
        this.props = props;
        this.actions = actions;
    }

    public FailureDecision decide(ClaimedEventView event, Classification c) {
        int retries = event.retryCount();
        switch (c.category()) {
            case PERMANENT -> {
                if (registry.isEnabled(PlaybookRegistry.INVALID_PAYLOAD)) {
                    return new FailureDecision(EventStatus.QUARANTINED, retries, 0, PlaybookRegistry.INVALID_PAYLOAD,
                            "INVALID_PAYLOAD: permanent " + c.code() + " – quarantined without retry; fix the producer or payload, then replay.", true);
                }
                return new FailureDecision(EventStatus.DEAD_LETTER, retries, 0, PlaybookRegistry.REPEATED_FAILURE,
                        "Permanent " + c.code() + " and INVALID_PAYLOAD playbook disabled – moved to dead letter queue.", true);
            }
            case TRANSIENT -> {
                if (registry.isEnabled(PlaybookRegistry.NETWORK_TIMEOUT) && retries < event.maxRetries()) {
                    return retry(event, retries, PlaybookRegistry.NETWORK_TIMEOUT, c, event.maxRetries());
                }
                return exhausted(event, EventStatus.DEAD_LETTER, c,
                        registry.isEnabled(PlaybookRegistry.NETWORK_TIMEOUT) ? "retry budget exhausted" : "NETWORK_TIMEOUT playbook disabled");
            }
            default -> {
                int limit = Math.min(event.maxRetries(), props.retry().unknownMaxRetries());
                if (registry.isEnabled(PlaybookRegistry.UNKNOWN_FAILURE) && retries < limit) {
                    return retry(event, retries, PlaybookRegistry.UNKNOWN_FAILURE, c, limit);
                }
                String reason = registry.isEnabled(PlaybookRegistry.UNKNOWN_FAILURE)
                        ? "bounded retry budget for unknown errors (" + limit + ") exhausted"
                        : "UNKNOWN_FAILURE playbook disabled";
                return exhausted(event, EventStatus.FAILED, c, reason);
            }
        }
    }

    private FailureDecision retry(ClaimedEventView event, int retries, String playbook, Classification c, int limit) {
        int next = retries + 1;
        long delay = retryPolicy.delayForRetry(next);
        return new FailureDecision(EventStatus.RETRY_SCHEDULED, next, delay, playbook,
                playbook + ": " + c.code() + " is " + c.category() + " – retry " + next + "/" + limit + " scheduled in "
                        + humanize(delay) + " (exponential backoff with jitter).", false);
    }

    private FailureDecision exhausted(ClaimedEventView event, EventStatus status, Classification c, String why) {
        return new FailureDecision(status, event.retryCount(), 0, PlaybookRegistry.REPEATED_FAILURE,
                "REPEATED_FAILURE: " + why + " after " + c.code() + " – moved to " + status
                        + " and grouped into an incident for investigation.", true);
    }

    /** Guardrail check for destination- or system-scoped playbooks (max executions per window and cooldown). */
    public Optional<String> guardrailViolation(String playbookCode, String scope) {
        Optional<RecoveryPlaybook> maybe = registry.get(playbookCode);
        if (maybe.isEmpty()) {
            return Optional.of("playbook " + playbookCode + " is not defined");
        }
        RecoveryPlaybook p = maybe.get();
        if (!p.isEnabled()) {
            return Optional.of("playbook " + playbookCode + " is disabled");
        }
        Instant now = Instant.now();
        long inWindow = actions.countExecutions(playbookCode, scope, now.minusSeconds(p.getExecutionWindowSeconds()), COUNTED);
        if (inWindow >= p.getMaxExecutions()) {
            return Optional.of("max executions reached (" + inWindow + "/" + p.getMaxExecutions() + " in "
                    + humanize(p.getExecutionWindowSeconds() * 1000L) + ")");
        }
        if (p.getCooldownSeconds() > 0 && scope != null) {
            Optional<Instant> last = actions.findFirstByPlaybookCodeAndScopeKeyAndStatusOrderByCreatedAtDesc(
                    playbookCode, scope, RecoveryActionStatus.COMPLETED).map(a -> a.getCreatedAt());
            if (last.isPresent() && Duration.between(last.get(), now).getSeconds() < p.getCooldownSeconds()) {
                return Optional.of("cooldown active (" + p.getCooldownSeconds() + "s)");
            }
        }
        return Optional.empty();
    }

    static String humanize(long ms) {
        if (ms < 1000) {
            return ms + "ms";
        }
        if (ms < 120_000) {
            return String.format("%.1fs", ms / 1000.0);
        }
        return (ms / 60_000) + "m";
    }
}
