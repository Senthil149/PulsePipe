package com.pulsepipe.recovery;

import com.pulsepipe.entity.EventStatus;

/**
 * What to do with an event after a failed attempt, plus the explanation shown to operators.
 *
 * @param openIncident whether the failure should be grouped into an incident
 */
public record FailureDecision(EventStatus newStatus, int newRetryCount, long retryDelayMs, String playbookCode,
                              String explanation, boolean openIncident) {
}
