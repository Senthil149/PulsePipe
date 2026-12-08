package com.pulsepipe.integration;

/** Pluggable per-event-type processing logic. */
public interface EventHandler {
    String eventType();

    DeliveryResult handle(EventContext context);
}
