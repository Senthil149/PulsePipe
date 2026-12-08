package com.pulsepipe.scheduler;

import com.pulsepipe.service.ApprovalService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class ApprovalExpiryScheduler {
    private final ApprovalService approvals;

    public ApprovalExpiryScheduler(ApprovalService approvals) {
        this.approvals = approvals;
    }

    @Scheduled(fixedDelay = 30_000, initialDelay = 10_000)
    public void expire() {
        approvals.expireOverdue();
    }
}
