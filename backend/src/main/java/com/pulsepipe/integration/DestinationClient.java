package com.pulsepipe.integration;

/**
 * Port to a downstream system. Implementations throw {@link DeliveryException},
 * {@link DestinationConnectionException} or any other exception on failure; the
 * failure classifier decides what each one means.
 */
public interface DestinationClient {
    DeliveryResult deliver(DeliveryRequest request);
}
