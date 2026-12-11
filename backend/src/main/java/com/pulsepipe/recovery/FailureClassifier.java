package com.pulsepipe.recovery;

import com.pulsepipe.entity.FailureCode;
import com.pulsepipe.integration.*;
import com.pulsepipe.util.Text;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/**
 * Deterministic failure classification. Rules are ordered from most to least specific; anything
 * not matched is UNKNOWN (bounded retry, then investigation) rather than guessed.
 */
@Component
public class FailureClassifier {

    public Classification classify(Throwable error) {
        Throwable t = unwrap(error);
        String message = Text.truncate(t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage(), 1000);

        if (t instanceof PayloadValidationException) {
            return Classification.of(FailureCode.INVALID_PAYLOAD,
                    "Business validation failed in the event handler; the same payload will fail again, so retrying cannot help.", message);
        }
        if (t instanceof UnsupportedEventTypeException) {
            return Classification.of(FailureCode.UNSUPPORTED_EVENT_TYPE,
                    "No handler is registered for this event type; a code or configuration change is required.", message);
        }
        if (t instanceof DeliveryTimeoutException || t instanceof TimeoutException || t instanceof SocketTimeoutException) {
            return Classification.of(FailureCode.NETWORK_TIMEOUT,
                    "The destination did not respond within the delivery timeout; timeouts are usually temporary.", message);
        }
        if (t instanceof DestinationConnectionException || t instanceof IOException) {
            return Classification.of(FailureCode.CONNECTION_ERROR,
                    "The destination could not be reached (connection refused or reset); network faults are usually temporary.", message);
        }
        if (t instanceof DeliveryException d) {
            int s = d.getStatusCode();
            if (s == 429) {
                return Classification.of(FailureCode.RATE_LIMITED, "HTTP 429: the destination asked us to slow down; retry after backoff.", message);
            }
            if (s == 503 || s == 502 || s == 504) {
                return Classification.of(FailureCode.SERVICE_UNAVAILABLE,
                        "HTTP " + s + ": the destination or its gateway is unavailable; this indicates a temporary outage.", message);
            }
            if (s >= 500) {
                return Classification.of(FailureCode.SERVER_ERROR,
                        "HTTP " + s + ": server-side error at the destination; treated as temporary and retried with backoff.", message);
            }
            if (s == 408) {
                return Classification.of(FailureCode.NETWORK_TIMEOUT, "HTTP 408: request timeout reported by the destination.", message);
            }
            if (s >= 400) {
                return Classification.of(FailureCode.REJECTED_BY_DESTINATION,
                        "HTTP " + s + ": the destination rejected the request content; resending the same payload will not succeed.", message);
            }
            if (s >= 300) {
                return Classification.of(FailureCode.REJECTED_BY_DESTINATION,
                        "HTTP " + s + ": unexpected redirect response; redirects are disabled for security and will not be retried.", message);
            }
        }
        return Classification.of(FailureCode.UNKNOWN_ERROR,
                "Unrecognised failure (" + t.getClass().getSimpleName() + "); given a small bounded retry budget, then flagged for investigation.", message);
    }

    static Throwable unwrap(Throwable t) {
        Throwable current = t;
        while ((current instanceof ExecutionException || current instanceof CompletionException) && current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }
}
