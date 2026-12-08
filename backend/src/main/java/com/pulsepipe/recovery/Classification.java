package com.pulsepipe.recovery;

import com.pulsepipe.entity.FailureCategory;
import com.pulsepipe.entity.FailureCode;

/** Result of classifying a failure, including a human-readable justification that is stored with the attempt. */
public record Classification(FailureCategory category, FailureCode code, String reason, String errorMessage) {
    public static Classification of(FailureCode code, String reason, String errorMessage) {
        return new Classification(code.category(), code, reason, errorMessage);
    }

    public boolean isTransient() {
        return category == FailureCategory.TRANSIENT;
    }
}
