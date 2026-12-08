package com.pulsepipe.integration.handler;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.integration.DestinationClient;
import org.springframework.stereotype.Component;

@Component
public class UserRegisteredHandler extends AbstractDeliveringHandler {
    public UserRegisteredHandler(DestinationClient client) {
        super(client);
    }

    @Override
    public String eventType() {
        return "USER_REGISTERED";
    }

    @Override
    protected void validate(JsonNode p) {
        require(p.path("email").asText("").matches("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$"), "email is not a valid address");
    }
}
