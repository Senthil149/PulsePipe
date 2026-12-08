package com.pulsepipe.controller;

import com.pulsepipe.dto.PageResponse;
import com.pulsepipe.dto.RecoveryDtos;
import com.pulsepipe.service.ApprovalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/v1/approvals")
@Tag(name = "Approvals", description = "Human approval for risky recovery actions")
public class ApprovalController {
    private final ApprovalService approvals;

    public ApprovalController(ApprovalService approvals) {
        this.approvals = approvals;
    }

    @GetMapping("/pending")
    public List<RecoveryDtos.ApprovalDto> pending() {
        return approvals.pending();
    }

    @GetMapping
    public PageResponse<RecoveryDtos.ApprovalDto> history(@RequestParam(defaultValue = "0") int page,
                                                          @RequestParam(defaultValue = "25") int size) {
        return approvals.history(page, size);
    }

    @PostMapping("/{id}/approve")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Approve and execute (ADMIN; approver must differ from requester)")
    public RecoveryDtos.ApprovalDto approve(@PathVariable long id, @Valid @RequestBody(required = false) RecoveryDtos.DecisionRequest body) {
        return approvals.approve(id, body == null ? null : body.comment());
    }

    @PostMapping("/{id}/reject")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Reject (ADMIN; comment required)")
    public RecoveryDtos.ApprovalDto reject(@PathVariable long id, @Valid @RequestBody RecoveryDtos.DecisionRequest body) {
        return approvals.reject(id, body.comment());
    }
}
