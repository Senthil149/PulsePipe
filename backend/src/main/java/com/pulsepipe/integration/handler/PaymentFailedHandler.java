package com.pulsepipe.integration.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.integration.DestinationClient;
import org.springframework.stereotype.Component;

@Component
public class PaymentFailedHandler extends AbstractDeliveringHandler {
    public PaymentFailedHandler(DestinationClient client) {
        super(client);
    }

    @Override
    public String eventType() {
        return "PAYMENT_FAILED";
    }

    @Override
    protected void validate(JsonNode p) {
        require(!p.path("reason").asText("").isBlank(), "reason must not be blank");
    }
}
