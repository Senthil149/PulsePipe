package com.pulsepipe.monitoring;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

@Component
public class WebhookCryptoHealthIndicator implements HealthIndicator {
    private final MonitoringHealthService healthService;

    public WebhookCryptoHealthIndicator(MonitoringHealthService healthService) {
        this.healthService = healthService;
    }

    @Override
    public Health health() {
        return healthService.evaluateWebhookCrypto();
    }
}
