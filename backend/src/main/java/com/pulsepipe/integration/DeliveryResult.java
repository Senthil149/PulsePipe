package com.pulsepipe.integration;

public record DeliveryResult(int statusCode, String message, boolean duplicate) {
}
