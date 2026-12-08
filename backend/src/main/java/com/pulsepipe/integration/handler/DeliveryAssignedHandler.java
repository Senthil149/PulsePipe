package com.pulsepipe.integration.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.integration.DestinationClient;
import org.springframework.stereotype.Component;

@Component
public class DeliveryAssignedHandler extends AbstractDeliveringHandler {
    public DeliveryAssignedHandler(DestinationClient client) {
        super(client);
    }

    @Override
    public String eventType() {
        return "DELIVERY_ASSIGNED";
    }

    @Override
    protected void validate(JsonNode p) {
        require(!p.path("courierId").asText("").isBlank(), "courierId must not be blank");
    }
}
