package com.pulsepipe.entity;

import java.util.EnumSet;
import java.util.Set;

public enum EventStatus {
    /** Reserved: accepted but not yet validated. The current ingestion path validates synchronously. */
    RECEIVED,
    PENDING,
    PROCESSING,
    RETRY_SCHEDULED,
    PROCESSED,
    /** Unknown errors exhausted their bounded retry budget; needs investigation. */
    FAILED,
    /** Transient errors exhausted their retry budget. */
    DEAD_LETTER,
    /** Permanent (payload/business) error; never retried automatically. */
    QUARANTINED;

    public static final Set<EventStatus> REPLAYABLE = EnumSet.of(DEAD_LETTER, FAILED, QUARANTINED);
    public static final Set<EventStatus> TERMINAL = EnumSet.of(PROCESSED, DEAD_LETTER, FAILED, QUARANTINED);
}
