package com.pulsepipe.monitoring;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

@Component
public class LeaseBacklogHealthIndicator implements HealthIndicator {
    private final MonitoringHealthService healthService;

    public LeaseBacklogHealthIndicator(MonitoringHealthService healthService) {
        this.healthService = healthService;
    }

    @Override
    public Health health() {
        return healthService.evaluateLeaseBacklog();
    }
}
