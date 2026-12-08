package com.pulsepipe.integration.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.integration.*;

/** Template: validate business rules, then deliver to the event type's destination. */
public abstract class AbstractDeliveringHandler implements EventHandler {
    private final DestinationClient client;

    protected AbstractDeliveringHandler(DestinationClient client) {
        this.client = client;
    }

    protected abstract void validate(JsonNode payload);

    @Override
    public DeliveryResult handle(EventContext ctx) {
        validate(ctx.payload());
        return client.deliver(new DeliveryRequest(ctx.destination(), ctx.eventId(), ctx.eventType(),
                ctx.attemptNumber(), ctx.payload()));
    }

    protected static void require(boolean condition, String message) {
        if (!condition) {
            throw new PayloadValidationException(message);
        }
    }

    protected static boolean positiveNumber(JsonNode node) {
        return node != null && node.isNumber() && node.decimalValue().signum() > 0;
    }
}
