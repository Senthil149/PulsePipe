package com.pulsepipe.entity;

/** Fine-grained failure codes. Each maps to exactly one {@link FailureCategory}. */
public enum FailureCode {
    NETWORK_TIMEOUT(FailureCategory.TRANSIENT),
    CONNECTION_ERROR(FailureCategory.TRANSIENT),
    SERVER_ERROR(FailureCategory.TRANSIENT),
    SERVICE_UNAVAILABLE(FailureCategory.TRANSIENT),
    RATE_LIMITED(FailureCategory.TRANSIENT),
    INVALID_PAYLOAD(FailureCategory.PERMANENT),
    REJECTED_BY_DESTINATION(FailureCategory.PERMANENT),
    UNSUPPORTED_EVENT_TYPE(FailureCategory.PERMANENT),
    UNKNOWN_ERROR(FailureCategory.UNKNOWN);

    private final FailureCategory category;

    FailureCode(FailureCategory category) {
        this.category = category;
    }

    public FailureCategory category() {
        return category;
    }
}
