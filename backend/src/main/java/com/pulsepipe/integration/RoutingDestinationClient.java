package com.pulsepipe.integration;

import com.pulsepipe.entity.Destination;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.integration.simulator.SimulatedDestinationClient;
import com.pulsepipe.integration.webhook.WebhookDestinationClient;
import com.pulsepipe.repository.DestinationRepository;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

/**
 * Routes delivery requests per destination based on {@code destinations.mode}:
 * {@code SIMULATED} delegates to {@link SimulatedDestinationClient}, and {@code WEBHOOK}
 * delegates to {@link WebhookDestinationClient}. Unknown or disabled destinations fail safely
 * without falling back to simulated delivery.
 */
@Primary
@Component
public class RoutingDestinationClient implements DestinationClient {
    private final DestinationRepository destinations;
    private final SimulatedDestinationClient simulated;
    private final WebhookDestinationClient webhook;

    public RoutingDestinationClient(DestinationRepository destinations,
                                    SimulatedDestinationClient simulated,
                                    WebhookDestinationClient webhook) {
        this.destinations = destinations;
        this.simulated = simulated;
        this.webhook = webhook;
    }

    @Override
    public DeliveryResult deliver(DeliveryRequest request) {
        Destination dest = destinations.findById(request.destination())
                .orElseThrow(() -> new DeliveryException(request.destination(), 404,
                        "Unknown destination '" + request.destination() + "'; delivery refused"));
        if (!dest.isEnabled()) {
            throw new DeliveryException(dest.getCode(), 403,
                    "Destination '" + dest.getCode() + "' is disabled; delivery refused");
        }
        return switch (dest.getMode()) {
            case SIMULATED -> simulated.deliver(request);
            case WEBHOOK -> webhook.deliver(request);
        };
    }
}
