package com.pulsepipe.integration;

/** The destination could not be reached at all (connection refused/reset). */
public class DestinationConnectionException extends RuntimeException {
    public DestinationConnectionException(String message) {
        super(message);
    }
}
