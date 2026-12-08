package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.UUID;

/**
 * What a handler sends downstream. {@code idempotencyKey} is the PulsePipe event id, so a destination
 * can discard duplicates produced by at-least-once delivery (retries, replays, lease recovery).
 */
public record DeliveryRequest(String destination, UUID idempotencyKey, String eventType, int attemptNumber,
                              JsonNode body) {
}
