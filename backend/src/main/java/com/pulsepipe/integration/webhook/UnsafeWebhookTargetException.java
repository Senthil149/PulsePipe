package com.pulsepipe.integration.webhook;

/**
 * Raised when a webhook URL or its resolved network address violates SSRF security rules.
 * Extends {@link IllegalArgumentException} so configuration and runtime callers share a uniform contract.
 */
public class UnsafeWebhookTargetException extends IllegalArgumentException {
    public UnsafeWebhookTargetException(String message) {
        super(message);
    }

    public UnsafeWebhookTargetException(String message, Throwable cause) {
        super(message, cause);
    }
}
