package com.pulsepipe.service;

import com.pulsepipe.dto.Mappers;
import com.pulsepipe.dto.PageResponse;
import com.pulsepipe.dto.RecoveryDtos;
import com.pulsepipe.entity.RecoveryActionStatus;
import com.pulsepipe.entity.RecoveryApproval;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.recovery.PlaybookRegistry;
import com.pulsepipe.repository.RecoveryActionRepository;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class PlaybookAdminService {
    private final PlaybookRegistry registry;
    private final RecoveryActionRepository actions;
    private final ApprovalService approvals;

    public PlaybookAdminService(PlaybookRegistry registry, RecoveryActionRepository actions, ApprovalService approvals) {
        this.registry = registry;
        this.actions = actions;
        this.approvals = approvals;
    }

    @Transactional(readOnly = true)
    public List<RecoveryDtos.PlaybookDto> list() {
        Instant now = Instant.now();
        return registry.all().stream().map(p -> Mappers.playbook(p, actions.countExecutions(p.getCode(), null,
                now.minusSeconds(p.getExecutionWindowSeconds()), EnumSet.of(RecoveryActionStatus.COMPLETED)))).toList();
    }

    /** Policy changes alter automated behaviour, so they are filed for approval rather than applied. */
    @Transactional
    public RecoveryDtos.OperationResult requestChange(String code, RecoveryDtos.PlaybookChangeRequest req) {
        registry.get(code).orElseThrow(() -> ApiException.notFound("Playbook"));
        if (PlaybookRegistry.POLICY_CHANGE.equals(code) && Boolean.FALSE.equals(req.enabled())) {
            throw ApiException.badRequest("NOT_ALLOWED", "The POLICY_CHANGE playbook cannot be disabled");
        }
        Map<String, Object> changes = new LinkedHashMap<>();
        if (req.enabled() != null) changes.put("enabled", req.enabled());
        if (req.maxExecutions() != null) changes.put("maxExecutions", req.maxExecutions());
        if (req.cooldownSeconds() != null) changes.put("cooldownSeconds", req.cooldownSeconds());
        if (req.executionWindowSeconds() != null) changes.put("executionWindowSeconds", req.executionWindowSeconds());
        if (changes.isEmpty()) {
            throw ApiException.badRequest("NO_CHANGES", "No changes requested");
        }
        RecoveryApproval approval = approvals.request(PlaybookRegistry.POLICY_CHANGE, "UPDATE_PLAYBOOK", null,
                Map.of("playbookCode", code, "changes", changes), req.reason(), 1);
        return new RecoveryDtos.OperationResult("Change to " + code + " is awaiting administrator approval",
                approval.getAction().getId(), approval.getId(), 1);
    }

    @Transactional(readOnly = true)
    public PageResponse<RecoveryDtos.RecoveryActionDto> actions(String playbook, int page, int size) {
        PageRequest pr = PageRequest.of(page, Math.min(size, 200));
        return playbook == null || playbook.isBlank()
                ? PageResponse.of(actions.findAllByOrderByCreatedAtDesc(pr), Mappers::action)
                : PageResponse.of(actions.findByPlaybookCodeOrderByCreatedAtDesc(playbook, pr), Mappers::action);
    }
}
