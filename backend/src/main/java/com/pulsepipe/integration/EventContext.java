package com.pulsepipe.integration;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.UUID;

public record EventContext(UUID eventId, String tenantId, String eventType, String destination, JsonNode payload,
                           int attemptNumber) {
}
