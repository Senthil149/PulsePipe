package com.pulsepipe.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.entity.ActionMode;
import com.pulsepipe.entity.RecoveryAction;
import com.pulsepipe.entity.RecoveryActionStatus;
import com.pulsepipe.repository.RecoveryActionRepository;
import com.pulsepipe.util.Jsons;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

/** Persists the trace of every recovery action (automatic, manual or approved). */
@Service
public class RecoveryActionService {
    private final RecoveryActionRepository repository;
    private final ApplicationEventPublisher publisher;

    public RecoveryActionService(RecoveryActionRepository repository, ApplicationEventPublisher publisher) {
        this.repository = repository;
        this.publisher = publisher;
    }

    @Transactional
    public RecoveryAction recordCompleted(String playbook, String actionType, ActionMode mode, RecoveryActionStatus status,
                                          String scope, String destination, Long eventDbId, Long incidentId,
                                          Map<String, ?> params, String reason, String result, int affected,
                                          String triggeredBy) {
        JsonNode p = Jsons.valueToTree(params == null ? Map.of() : params);
        RecoveryAction action = new RecoveryAction(playbook, actionType, mode, status, scope, destination, p, reason, triggeredBy);
        action.setEventDbId(eventDbId);
        action.setIncidentId(incidentId);
        if (status != RecoveryActionStatus.PENDING_APPROVAL) {
            action.complete(status, result, affected);
        }
        RecoveryAction saved = repository.save(action);
        if (eventDbId == null) {
            // Event-level actions are already visible as event signals; only surface system-level ones.
            publisher.publishEvent(PipelineSignal.system("RECOVERY_ACTION", destination,
                    (playbook == null ? actionType : playbook) + ": " + (result == null ? reason : result),
                    Map.of("actionId", saved.getId(), "status", status.name(), "mode", mode.name())));
        }
        return saved;
    }
}
