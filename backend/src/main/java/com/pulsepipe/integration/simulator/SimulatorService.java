package com.pulsepipe.integration.simulator;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pulsepipe.audit.AuditService;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.dto.EventDtos;
import com.pulsepipe.dto.OpsDtos;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.repository.DestinationRepository;
import com.pulsepipe.security.AuthPrincipal;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.service.EventIngestionService;
import com.pulsepipe.service.EventTypeService;
import com.pulsepipe.util.Jsons;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/**
 * DEMONSTRATION ONLY: generates plausible-looking synthetic events (fake ids, no real people or
 * payments) and submits them through the normal ingestion path, so everything downstream is the
 * real engine operating on real rows.
 */
@Service
public class SimulatorService {
    public static final String TENANT = "demo";
    private static final AuthPrincipal SIMULATOR = new AuthPrincipal("simulator", "OPERATOR", TENANT, AuthPrincipal.Kind.USER);

    private final EventIngestionService ingestion;
    private final EventTypeService eventTypes;
    private final FailureInjectionRegistry injections;
    private final SimulatedDestinationClient client;
    private final DestinationRepository destinations;
    private final AuditService audit;
    private final PulsePipeProperties props;
    private volatile boolean trafficEnabled;
    private volatile int trafficRate;

    public SimulatorService(EventIngestionService ingestion, EventTypeService eventTypes, FailureInjectionRegistry injections,
                            SimulatedDestinationClient client, DestinationRepository destinations, AuditService audit,
                            PulsePipeProperties props) {
        this.ingestion = ingestion;
        this.eventTypes = eventTypes;
        this.injections = injections;
        this.client = client;
        this.destinations = destinations;
        this.audit = audit;
        this.props = props;
        this.trafficRate = props.simulator().trafficEventsPerSecond();
    }

    public EventDtos.BatchResponse generate(int count, List<String> types, int invalidPercent) {
        requireEnabled();
        List<String> pool = types == null || types.isEmpty()
                ? eventTypes.list().stream().filter(OpsDtos.EventTypeDto::enabled).map(OpsDtos.EventTypeDto::code).toList()
                : types;
        List<EventDtos.EventRequest> requests = new ArrayList<>(count);
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int i = 0; i < count; i++) {
            String type = pool.get(r.nextInt(pool.size()));
            boolean invalid = r.nextInt(100) < invalidPercent;
            requests.add(new EventDtos.EventRequest(type, payload(type, invalid), "sim-" + UUID.randomUUID(), null));
        }
        List<EventDtos.BatchItemResult> all = new ArrayList<>();
        int accepted = 0, dup = 0, rejected = 0;
        for (int from = 0; from < requests.size(); from += props.ingestion().maxBatchSize()) {
            EventDtos.BatchResponse resp = ingestion.ingestBatch(requests.subList(from, Math.min(requests.size(),
                    from + props.ingestion().maxBatchSize())), SIMULATOR, "SIMULATOR");
            accepted += resp.accepted();
            dup += resp.duplicates();
            rejected += resp.rejected();
            all.addAll(resp.results());
        }
        return new EventDtos.BatchResponse(accepted, dup, rejected, all.size() > 50 ? all.subList(0, 50) : all);
    }

    /** Builds a synthetic payload. "Invalid" payloads pass schema checks but fail business validation. */
    static ObjectNode payload(String type, boolean invalid) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        ObjectNode p = Jsons.object();
        String orderId = "ord-" + (100000 + r.nextInt(900000));
        switch (type) {
            case "ORDER_CREATED" -> {
                p.put("orderId", orderId).put("customerId", "cust-" + r.nextInt(5000));
                var items = p.putArray("items");
                if (!invalid) {
                    for (int i = 0; i < 1 + r.nextInt(3); i++) {
                        items.addObject().put("sku", "SKU-" + (1000 + r.nextInt(500))).put("qty", 1 + r.nextInt(4));
                    }
                }
                p.put("totalAmount", invalid ? -5 : Math.round(r.nextDouble(5, 500) * 100) / 100.0);
            }
            case "PAYMENT_COMPLETED" -> p.put("paymentId", "pay-" + UUID.randomUUID().toString().substring(0, 8)).put("orderId", orderId)
                    .put("amount", Math.round(r.nextDouble(5, 500) * 100) / 100.0).put("currency", invalid ? "dollars" : "USD");
            case "PAYMENT_FAILED" -> p.put("paymentId", "pay-" + UUID.randomUUID().toString().substring(0, 8)).put("orderId", orderId)
                    .put("reason", invalid ? "" : List.of("card_declined", "insufficient_funds", "expired_card").get(r.nextInt(3)));
            case "INVENTORY_UPDATED" -> p.put("sku", "SKU-" + (1000 + r.nextInt(500))).put("quantity", invalid ? -3 : r.nextInt(0, 400));
            case "USER_REGISTERED" -> p.put("userId", "usr-" + r.nextInt(100000))
                    .put("email", invalid ? "not-an-email" : "user" + r.nextInt(100000) + "@example.test");
            case "DELIVERY_ASSIGNED" -> p.put("deliveryId", "dlv-" + r.nextInt(100000)).put("orderId", orderId)
                    .put("courierId", invalid ? "" : "courier-" + r.nextInt(300));
            default -> p.put("value", r.nextInt());
        }
        p.put("simulated", true);
        return p;
    }

    public OpsDtos.FailureInjectionDto inject(String destination, OpsDtos.FailureInjectionRequest req) {
        requireEnabled();
        FailureMode mode;
        try {
            mode = FailureMode.valueOf(req.mode().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("INVALID_MODE", "Unknown mode " + req.mode() + "; valid: " + Arrays.toString(FailureMode.values()));
        }
        if (!destinations().contains(destination)) {
            throw ApiException.notFound("Destination " + destination);
        }
        destinations.findById(destination).ifPresent(d -> {
            if (d.getMode() == DestinationMode.WEBHOOK) {
                throw ApiException.conflict("WEBHOOK_DESTINATION",
                        "Failure injection is only supported for SIMULATED destinations; '" + destination + "' is configured as WEBHOOK");
            }
        });
        int rate = req.failureRatePercent() == null ? 100 : req.failureRatePercent();
        Instant expires = req.durationSeconds() == null ? null : Instant.now().plusSeconds(req.durationSeconds());
        var inj = injections.set(destination, mode, rate, expires, req.maxFailures());
        audit.record(CurrentActor.name(), "FAILURE_INJECTED", "Destination", destination,
                Map.of("mode", mode.name(), "rate", rate, "durationSeconds", String.valueOf(req.durationSeconds()),
                        "maxFailures", String.valueOf(req.maxFailures())));
        return toDto(inj);
    }

    public void clearInjection(String destination) {
        injections.clear(destination);
        audit.record(CurrentActor.name(), "FAILURE_INJECTION_CLEARED", "Destination", destination, Map.of());
    }

    public OpsDtos.SimulatorStatus status() {
        return new OpsDtos.SimulatorStatus(props.simulator().enabled(), trafficEnabled, trafficRate,
                injections.active().stream().map(SimulatorService::toDto).toList(), destinations(),
                client.deliveredByDestination(),
                "All destinations are simulated demonstration integrations. No real orders, payments or users are involved.");
    }

    public OpsDtos.SimulatorStatus setTraffic(boolean enabled, Integer rate) {
        requireEnabled();
        this.trafficEnabled = enabled;
        if (rate != null) {
            this.trafficRate = rate;
        }
        audit.record(CurrentActor.name(), enabled ? "TRAFFIC_STARTED" : "TRAFFIC_STOPPED", "Simulator", null, Map.of("rate", trafficRate));
        return status();
    }

    @Scheduled(fixedRate = 1000, initialDelay = 5000)
    public void emitTraffic() {
        if (trafficEnabled && props.simulator().enabled()) {
            generate(trafficRate, null, 3);
        }
    }

    public List<String> destinations() {
        return eventTypes.list().stream().map(OpsDtos.EventTypeDto::destination).distinct().sorted().toList();
    }

    private void requireEnabled() {
        if (!props.simulator().enabled()) {
            throw ApiException.forbidden("SIMULATOR_DISABLED", "The demonstration simulator is disabled in this environment");
        }
    }

    private static OpsDtos.FailureInjectionDto toDto(FailureInjectionRegistry.Injection i) {
        return new OpsDtos.FailureInjectionDto(i.destination, i.mode.name(), i.ratePercent, i.expiresAt, i.remainingFailures(), i.injectedFailures());
    }
}
