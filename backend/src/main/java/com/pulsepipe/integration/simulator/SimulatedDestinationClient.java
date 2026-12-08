package com.pulsepipe.integration.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.integration.*;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * DEMONSTRATION INTEGRATION. Stands in for downstream services (orders, payments, ...). Nothing real
 * is charged, shipped or stored. It sleeps for a realistic latency, honours injected failures, and
 * de-duplicates by idempotency key the way a well-behaved downstream API would.
 *
 * <p>Per-event failure directives (for deterministic tests and demos): a payload may contain
 * {@code "_simulate": {"mode": "NETWORK_ERROR", "failTimes": 2}} which fails the first
 * {@code failTimes} attempts of that event. Disabled when {@code pulsepipe.simulator.enabled=false}.
 */
@Component
public class SimulatedDestinationClient implements DestinationClient {
    private final FailureInjectionRegistry injections;
    private final PulsePipeProperties props;
    private final Set<UUID> delivered = Collections.newSetFromMap(Collections.synchronizedMap(
            new LinkedHashMap<>(16, 0.75f, false) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<UUID, Boolean> eldest) {
                    return size() > 200_000;
                }
            }));
    private final Map<String, AtomicLong> deliveredCount = new ConcurrentHashMap<>();

    public SimulatedDestinationClient(FailureInjectionRegistry injections, PulsePipeProperties props) {
        this.injections = injections;
        this.props = props;
    }

    @Override
    public DeliveryResult deliver(DeliveryRequest request) {
        sleep(props.simulator().baseLatencyMs() + ThreadLocalRandom.current().nextLong(props.simulator().latencyJitterMs() + 1));
        Optional<FailureMode> failure = perEventDirective(request).or(() -> injections.nextFailure(request.destination()));
        failure.ifPresent(mode -> fail(mode, request.destination()));

        if (!delivered.add(request.idempotencyKey())) {
            return new DeliveryResult(200, "Duplicate delivery ignored by " + request.destination() + " (idempotency key seen before)", true);
        }
        deliveredCount.computeIfAbsent(request.destination(), d -> new AtomicLong()).incrementAndGet();
        return new DeliveryResult(202, "Accepted by simulated " + request.destination(), false);
    }

    public Map<String, Long> deliveredByDestination() {
        Map<String, Long> out = new LinkedHashMap<>();
        deliveredCount.forEach((k, v) -> out.put(k, v.get()));
        return out;
    }

    public void forget(UUID idempotencyKey) {
        delivered.remove(idempotencyKey);
    }

    private Optional<FailureMode> perEventDirective(DeliveryRequest request) {
        if (!props.simulator().enabled()) {
            return Optional.empty();
        }
        JsonNode directive = request.body().path("_simulate");
        if (!directive.isObject()) {
            return Optional.empty();
        }
        int failTimes = directive.path("failTimes").asInt(Integer.MAX_VALUE);
        if (request.attemptNumber() > failTimes) {
            return Optional.empty();
        }
        try {
            return Optional.of(FailureMode.valueOf(directive.path("mode").asText("NONE"))).filter(m -> m != FailureMode.NONE);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private void fail(FailureMode mode, String destination) {
        switch (mode) {
            case NETWORK_ERROR -> throw new DestinationConnectionException("Connection reset by peer: " + destination);
            case TIMEOUT -> {
                sleep(props.worker().deliveryTimeoutMs() * 3);
                throw new DeliveryTimeoutException("Simulated destination did not answer in time: " + destination);
            }
            case SERVER_ERROR -> throw new DeliveryException(destination, 500, "HTTP 500 Internal Server Error from " + destination);
            case OUTAGE -> throw new DeliveryException(destination, 503, "HTTP 503 Service Unavailable from " + destination);
            case PERMANENT_REJECTION -> throw new DeliveryException(destination, 422,
                    "HTTP 422 Unprocessable Entity from " + destination + ": payload rejected by destination contract");
            case UNKNOWN_ERROR -> throw new IllegalStateException("Unexpected response format from " + destination + ": missing 'status' field");
            default -> {
            }
        }
    }

    private static void sleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DeliveryTimeoutException("Delivery interrupted");
        }
    }
}
