package com.pulsepipe.scheduler;

import com.pulsepipe.circuitbreaker.CircuitBreakerService;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Moves OPEN circuits to HALF_OPEN when their timeout elapses, even if no events are waiting. */
@Component
public class CircuitMaintenanceScheduler {
    private final CircuitBreakerService circuit;

    public CircuitMaintenanceScheduler(CircuitBreakerService circuit) {
        this.circuit = circuit;
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 2000)
    public void maintain() {
        circuit.maintain();
    }
}
