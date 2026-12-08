package com.pulsepipe.integration;

public class DeliveryTimeoutException extends RuntimeException {
    public DeliveryTimeoutException(String message) {
        super(message);
    }
}
