package com.pulsepipe.integration.simulator;

/** Failure behaviours the demonstration destinations can be told to exhibit. */
public enum FailureMode {
    NONE,
    /** Connection refused/reset. */
    NETWORK_ERROR,
    /** Response slower than the delivery timeout. */
    TIMEOUT,
    /** HTTP 500. */
    SERVER_ERROR,
    /** HTTP 503 on every call: a full outage. */
    OUTAGE,
    /** HTTP 422: the destination rejects the payload. */
    PERMANENT_REJECTION,
    /** An unexpected exception type that the classifier does not recognise. */
    UNKNOWN_ERROR
}
