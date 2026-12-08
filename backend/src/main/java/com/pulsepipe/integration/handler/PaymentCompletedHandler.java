package com.pulsepipe.integration.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.integration.DestinationClient;
import org.springframework.stereotype.Component;

@Component
public class PaymentCompletedHandler extends AbstractDeliveringHandler {
    public PaymentCompletedHandler(DestinationClient client) {
        super(client);
    }

    @Override
    public String eventType() {
        return "PAYMENT_COMPLETED";
    }

    @Override
    protected void validate(JsonNode p) {
        require(positiveNumber(p.get("amount")), "amount must be a positive number");
        require(p.path("currency").asText("").matches("^[A-Z]{3}$"), "currency must be an ISO-4217 code such as USD");
    }
}
