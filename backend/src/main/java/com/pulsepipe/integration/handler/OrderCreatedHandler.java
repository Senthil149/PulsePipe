package com.pulsepipe.integration.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.integration.DestinationClient;
import org.springframework.stereotype.Component;

@Component
public class OrderCreatedHandler extends AbstractDeliveringHandler {
    public OrderCreatedHandler(DestinationClient client) {
        super(client);
    }

    @Override
    public String eventType() {
        return "ORDER_CREATED";
    }

    @Override
    protected void validate(JsonNode p) {
        require(p.path("items").isArray() && !p.path("items").isEmpty(), "items must be a non-empty array");
        require(positiveNumber(p.get("totalAmount")), "totalAmount must be a positive number");
    }
}
