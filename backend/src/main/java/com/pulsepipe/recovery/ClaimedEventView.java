package com.pulsepipe.recovery;

/** The fields of an event that recovery decisions depend on. */
public interface ClaimedEventView {
    int retryCount();

    int maxRetries();

    String destination();
}
