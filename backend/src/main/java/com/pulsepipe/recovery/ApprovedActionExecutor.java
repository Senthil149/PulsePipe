package com.pulsepipe.recovery;

import com.pulsepipe.entity.RecoveryAction;

/** Executes a risky action after an administrator approved it. */
public interface ApprovedActionExecutor {
    String actionType();

    /** @return human-readable result; the number of affected items is reported via {@link Result}. */
    Result execute(RecoveryAction action);

    record Result(String message, int affected) {
    }
}
