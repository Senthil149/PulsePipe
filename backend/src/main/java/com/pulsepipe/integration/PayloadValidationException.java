package com.pulsepipe.integration;

/** Business validation failed. Retrying cannot help, so this is always classified PERMANENT. */
public class PayloadValidationException extends RuntimeException {
    public PayloadValidationException(String message) {
        super(message);
    }
}
