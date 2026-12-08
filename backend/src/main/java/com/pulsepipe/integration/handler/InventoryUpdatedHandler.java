package com.pulsepipe.integration.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.integration.DestinationClient;
import org.springframework.stereotype.Component;

@Component
public class InventoryUpdatedHandler extends AbstractDeliveringHandler {
    public InventoryUpdatedHandler(DestinationClient client) {
        super(client);
    }

    @Override
    public String eventType() {
        return "INVENTORY_UPDATED";
    }

    @Override
    protected void validate(JsonNode p) {
        require(p.path("quantity").canConvertToInt() && p.path("quantity").isIntegralNumber() && p.path("quantity").asInt() >= 0,
                "quantity must be a non-negative integer");
    }
}
