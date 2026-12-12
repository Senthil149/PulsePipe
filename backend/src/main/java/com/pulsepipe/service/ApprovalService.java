package com.pulsepipe.service;

import com.pulsepipe.analytics.PipelineSignal;
import com.pulsepipe.audit.AuditService;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.dto.Mappers;
import com.pulsepipe.dto.PageResponse;
import com.pulsepipe.dto.RecoveryDtos;
import com.pulsepipe.entity.*;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.recovery.ApprovedActionExecutor;
import com.pulsepipe.repository.RecoveryActionRepository;
import com.pulsepipe.repository.RecoveryApprovalRepository;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.util.Jsons;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Human-in-the-loop gate for risky recovery actions. A request creates a PENDING_APPROVAL action that
 * nothing can execute except {@link #approve}, which requires ADMIN, a non-expired request and (by
 * default) an approver different from the requester (four-eyes principle).
 */
@Service
public class ApprovalService {
    private static final Logger log = LoggerFactory.getLogger(ApprovalService.class);

    private final RecoveryApprovalRepository approvals;
    private final RecoveryActionRepository actions;
    private final AuditService audit;
    private final ApplicationEventPublisher publisher;
    private final PulsePipeProperties props;
    private final Map<String, ApprovedActionExecutor> executors;

    public ApprovalService(RecoveryApprovalRepository approvals, RecoveryActionRepository actions, AuditService audit,
                           ApplicationEventPublisher publisher, PulsePipeProperties props, List<ApprovedActionExecutor> executors) {
        this.approvals = approvals;
        this.actions = actions;
        this.audit = audit;
        this.publisher = publisher;
        this.props = props;
        this.executors = executors.stream().collect(Collectors.toMap(ApprovedActionExecutor::actionType, Function.identity()));
    }

    @Transactional
    public RecoveryApproval request(String playbookCode, String actionType, String destination, Map<String, ?> params,
                                    String reason, int affected) {
        if (!executors.containsKey(actionType)) {
            throw new IllegalArgumentException("No executor for " + actionType);
        }
        String requester = CurrentActor.name();
        RecoveryAction action = new RecoveryAction(playbookCode, actionType, ActionMode.APPROVAL, RecoveryActionStatus.PENDING_APPROVAL,
                null, destination, Jsons.valueToTree(params), reason, requester);
        action = actions.save(action);
        Instant expires = Instant.now().plus(props.approval().ttlMinutes(), ChronoUnit.MINUTES);
        RecoveryApproval approval = approvals.save(new RecoveryApproval(action, requester, expires));
        audit.record(requester, "APPROVAL_REQUESTED", "RecoveryApproval", approval.getId(),
                Map.of("actionType", actionType, "affected", affected, "reason", reason));
        publisher.publishEvent(PipelineSignal.system("APPROVAL", destination,
                requester + " requested " + actionType + " (" + affected + " item(s)) – awaiting admin approval",
                Map.of("approvalId", approval.getId(), "status", "PENDING")));
        return approval;
    }

    @Transactional(noRollbackFor = ApiException.class)
    public RecoveryDtos.ApprovalDto approve(long id, String comment) {
        RecoveryApproval approval = lockPending(id);
        String approver = CurrentActor.name();
        if (props.approval().requireDistinctApprover() && approver.equals(approval.getRequestedBy())) {
            audit.record(approver, "APPROVAL_SELF_APPROVE_BLOCKED", "RecoveryApproval", id, Map.of());
            throw ApiException.forbidden("SELF_APPROVAL_FORBIDDEN", "The requester cannot approve their own request (four-eyes rule)");
        }
        approval.decide(ApprovalDecision.APPROVED, approver, comment);
        RecoveryAction action = approval.getAction();
        action.setStatus(RecoveryActionStatus.EXECUTING);
        audit.record(approver, "APPROVAL_GRANTED", "RecoveryApproval", id, Map.of("actionType", action.getActionType()));
        try {
            ApprovedActionExecutor.Result r = executors.get(action.getActionType()).execute(action);
            action.complete(RecoveryActionStatus.COMPLETED, r.message(), r.affected());
            audit.record(approver, "RECOVERY_EXECUTED", "RecoveryAction", action.getId(),
                    Map.of("result", r.message(), "affected", r.affected()));
        } catch (RuntimeException ex) {
            log.error("Approved action {} failed", action.getId(), ex);
            action.complete(RecoveryActionStatus.FAILED, "Execution failed: " + ex.getMessage(), 0);
            audit.record(approver, "RECOVERY_FAILED", "RecoveryAction", action.getId(), Map.of("error", String.valueOf(ex.getMessage())));
        }
        publisher.publishEvent(PipelineSignal.system("APPROVAL", action.getDestination(),
                "Approved by " + approver + ": " + action.getResult(), Map.of("approvalId", id, "status", "APPROVED")));
        return Mappers.approval(approval);
    }

    @Transactional(noRollbackFor = ApiException.class)
    public RecoveryDtos.ApprovalDto reject(long id, String comment) {
        if (comment == null || comment.isBlank()) {
            throw ApiException.badRequest("COMMENT_REQUIRED", "A comment explaining the rejection is required");
        }
        RecoveryApproval approval = lockPending(id);
        String approver = CurrentActor.name();
        approval.decide(ApprovalDecision.REJECTED, approver, comment);
        approval.getAction().complete(RecoveryActionStatus.REJECTED, "Rejected by " + approver + ": " + comment, 0);
        audit.record(approver, "APPROVAL_REJECTED", "RecoveryApproval", id, Map.of("comment", comment));
        publisher.publishEvent(PipelineSignal.system("APPROVAL", approval.getAction().getDestination(),
                "Rejected by " + approver, Map.of("approvalId", id, "status", "REJECTED")));
        return Mappers.approval(approval);
    }

    private RecoveryApproval lockPending(long id) {
        RecoveryApproval approval = approvals.findByIdForUpdate(id).orElseThrow(() -> ApiException.notFound("Approval request"));
        if (approval.getDecision() == ApprovalDecision.EXPIRED) {
            throw ApiException.conflict("APPROVAL_EXPIRED", "This request expired at " + approval.getExpiresAt());
        }
        if (!approval.isPending()) {
            throw ApiException.conflict("ALREADY_DECIDED", "This request was already " + approval.getDecision());
        }
        if (approval.getExpiresAt().isBefore(Instant.now())) {
            expire(approval);
            throw ApiException.conflict("APPROVAL_EXPIRED", "This request expired at " + approval.getExpiresAt());
        }
        return approval;
    }

    private void expire(RecoveryApproval approval) {
        approval.decide(ApprovalDecision.EXPIRED, "system:approval-expiry", "Not decided before " + approval.getExpiresAt());
        approval.getAction().complete(RecoveryActionStatus.EXPIRED, "Expired without a decision; nothing was executed", 0);
        audit.record("system:approval-expiry", "APPROVAL_EXPIRED", "RecoveryApproval", approval.getId(), Map.of());
    }

    @Transactional
    public int expireOverdue() {
        // FOR UPDATE SKIP LOCKED lets multiple instances expire disjoint batches without double-auditing.
        List<RecoveryApproval> overdue = approvals.findOverdueForUpdateSkipLocked(Instant.now());
        overdue.forEach(this::expire);
        return overdue.size();
    }

    @Transactional(readOnly = true)
    public List<RecoveryDtos.ApprovalDto> pending() {
        return approvals.findByDecisionIsNullOrderByRequestedAtDesc().stream().map(Mappers::approval).toList();
    }

    @Transactional(readOnly = true)
    public PageResponse<RecoveryDtos.ApprovalDto> history(int page, int size) {
        return PageResponse.of(approvals.findAllByOrderByRequestedAtDesc(PageRequest.of(page, Math.min(size, 100))), Mappers::approval);
    }
}
