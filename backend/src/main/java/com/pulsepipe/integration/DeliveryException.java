package com.pulsepipe.integration;

/** A destination answered with a non-success status code. */
public class DeliveryException extends RuntimeException {
    private final String destination;
    private final int statusCode;

    public DeliveryException(String destination, int statusCode, String message) {
        super(message);
        this.destination = destination;
        this.statusCode = statusCode;
    }

    public String getDestination() { return destination; }
    public int getStatusCode() { return statusCode; }
}
