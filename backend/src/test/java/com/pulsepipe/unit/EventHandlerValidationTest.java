package com.pulsepipe.unit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsepipe.integration.*;
import com.pulsepipe.integration.handler.*;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EventHandlerValidationTest {
    private final ObjectMapper m = new ObjectMapper();
    private final DestinationClient ok = r -> new DeliveryResult(202, "ok", false);

    private EventContext ctx(String type, String json) throws Exception {
        return new EventContext(UUID.randomUUID(), "t", type, "dest", m.readTree(json), 1);
    }

    @Test
    void validPayloadIsDelivered() throws Exception {
        assertThat(new OrderCreatedHandler(ok).handle(ctx("ORDER_CREATED", "{\"items\":[{\"sku\":\"a\"}],\"totalAmount\":3.5}")).statusCode()).isEqualTo(202);
        assertThat(new PaymentCompletedHandler(ok).handle(ctx("PAYMENT_COMPLETED", "{\"amount\":1,\"currency\":\"EUR\"}")).statusCode()).isEqualTo(202);
        assertThat(new UserRegisteredHandler(ok).handle(ctx("USER_REGISTERED", "{\"email\":\"a@b.co\"}")).statusCode()).isEqualTo(202);
    }

    @Test
    void businessRuleViolationsArePermanent() {
        assertThatThrownBy(() -> new OrderCreatedHandler(ok).handle(ctx("ORDER_CREATED", "{\"items\":[],\"totalAmount\":3}")))
                .isInstanceOf(PayloadValidationException.class).hasMessageContaining("items");
        assertThatThrownBy(() -> new PaymentCompletedHandler(ok).handle(ctx("PAYMENT_COMPLETED", "{\"amount\":1,\"currency\":\"usd\"}")))
                .isInstanceOf(PayloadValidationException.class).hasMessageContaining("currency");
        assertThatThrownBy(() -> new InventoryUpdatedHandler(ok).handle(ctx("INVENTORY_UPDATED", "{\"quantity\":-1}")))
                .isInstanceOf(PayloadValidationException.class);
        assertThatThrownBy(() -> new UserRegisteredHandler(ok).handle(ctx("USER_REGISTERED", "{\"email\":\"nope\"}")))
                .isInstanceOf(PayloadValidationException.class);
    }

    @Test
    void registryRejectsUnknownTypes() {
        HandlerRegistry registry = new HandlerRegistry(java.util.List.of(new OrderCreatedHandler(ok)));
        assertThatThrownBy(() -> registry.get("NOPE")).isInstanceOf(UnsupportedEventTypeException.class);
    }
}
