package com.pulsepipe.integration;

public class UnsupportedEventTypeException extends RuntimeException {
    public UnsupportedEventTypeException(String eventType) {
        super("No handler registered for event type " + eventType);
    }
}
