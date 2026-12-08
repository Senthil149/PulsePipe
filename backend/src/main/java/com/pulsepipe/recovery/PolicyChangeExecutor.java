package com.pulsepipe.recovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.entity.RecoveryAction;
import com.pulsepipe.entity.RecoveryPlaybook;
import com.pulsepipe.repository.RecoveryPlaybookRepository;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;

/** Applies an approved playbook change and refreshes the in-memory registry after commit. */
@Component
public class PolicyChangeExecutor implements ApprovedActionExecutor {
    private final RecoveryPlaybookRepository playbooks;
    private final PlaybookRegistry registry;

    public PolicyChangeExecutor(RecoveryPlaybookRepository playbooks, PlaybookRegistry registry) {
        this.playbooks = playbooks;
        this.registry = registry;
    }

    @Override
    public String actionType() {
        return "UPDATE_PLAYBOOK";
    }

    @Override
    public Result execute(RecoveryAction action) {
        String code = action.getParameters().path("playbookCode").asText();
        RecoveryPlaybook p = playbooks.findById(code).orElseThrow(() -> new IllegalStateException("Playbook " + code + " no longer exists"));
        JsonNode c = action.getParameters().path("changes");
        List<String> applied = new ArrayList<>();
        if (c.has("enabled")) { p.setEnabled(c.get("enabled").asBoolean()); applied.add("enabled=" + p.isEnabled()); }
        if (c.has("maxExecutions")) { p.setMaxExecutions(c.get("maxExecutions").asInt()); applied.add("maxExecutions=" + p.getMaxExecutions()); }
        if (c.has("cooldownSeconds")) { p.setCooldownSeconds(c.get("cooldownSeconds").asInt()); applied.add("cooldownSeconds=" + p.getCooldownSeconds()); }
        if (c.has("executionWindowSeconds")) { p.setExecutionWindowSeconds(c.get("executionWindowSeconds").asInt()); applied.add("executionWindowSeconds=" + p.getExecutionWindowSeconds()); }
        playbooks.save(p);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    registry.refresh();
                }
            });
        }
        return new Result("Playbook " + code + " updated: " + String.join(", ", applied), 1);
    }
}
