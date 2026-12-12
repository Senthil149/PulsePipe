package com.pulsepipe.unit;

import com.pulsepipe.audit.AuditService;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.dto.DestinationDtos;
import com.pulsepipe.entity.Destination;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.integration.DestinationRegistry;
import com.pulsepipe.integration.webhook.WebhookDestinationClient;
import com.pulsepipe.integration.webhook.WebhookSecretCipher;
import com.pulsepipe.integration.webhook.WebhookUrlValidator;
import com.pulsepipe.repository.DestinationRepository;
import com.pulsepipe.service.DestinationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DestinationServiceTest {
    private DestinationRepository repository;
    private DestinationRegistry registry;
    private WebhookSecretCipher unconfiguredCipher;
    private WebhookUrlValidator urlValidator;
    private WebhookDestinationClient webhookClient;
    private AuditService audit;
    private JdbcTemplate jdbc;
    private DestinationService service;

    @BeforeEach
    void setUp() {
        PulsePipeProperties props = new PulsePipeProperties(
                null, null, null, null, null, null, null, null, null,
                new PulsePipeProperties.Webhook(null, 5000, 4096, 24, false));
        repository = mock(DestinationRepository.class);
        registry = mock(DestinationRegistry.class);
        unconfiguredCipher = new WebhookSecretCipher((String) null);
        urlValidator = new WebhookUrlValidator(props);
        webhookClient = mock(WebhookDestinationClient.class);
        audit = mock(AuditService.class);
        jdbc = mock(JdbcTemplate.class);
        service = new DestinationService(
                repository, registry, unconfiguredCipher, urlValidator, webhookClient, audit, jdbc, props);
    }

    @Test
    void rejectsWebhookCreationWhenMasterKeyMissing() {
        var req = new DestinationDtos.CreateDestinationRequest(
                "billing-hook", "Billing Webhook", DestinationMode.WEBHOOK,
                "https://hooks.example.com/events", 5000, Map.of(), true);
        when(repository.existsById("billing-hook")).thenReturn(false);

        assertThatThrownBy(() -> service.create(req))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
                    assertThat(api.getCode()).isEqualTo("WEBHOOK_MASTER_KEY_MISSING");
                });
        verify(repository, never()).saveAndFlush(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void rejectsWebhookActivationOrRotationWithoutMasterKey() {
        Destination simulated = new Destination("billing-hook", "Billing", DestinationMode.SIMULATED);
        when(repository.findByCodeForUpdate("billing-hook")).thenReturn(Optional.of(simulated));

        var updateReq = new DestinationDtos.UpdateDestinationRequest(
                "Billing Webhook", DestinationMode.WEBHOOK, "https://hooks.example.com/events",
                5000, Map.of(), true);

        assertThatThrownBy(() -> service.update("billing-hook", updateReq))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getCode()).isEqualTo("WEBHOOK_MASTER_KEY_MISSING"));

        Destination webhook = new Destination("billing-hook", "Billing", DestinationMode.WEBHOOK);
        webhook.setEndpointUrl("https://hooks.example.com/events");
        webhook.setSigningSecretEnc("existing-ciphertext");
        when(repository.findByCodeForUpdate("billing-hook")).thenReturn(Optional.of(webhook));

        assertThatThrownBy(() -> service.rotateSecret("billing-hook"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> assertThat(((ApiException) ex).getCode()).isEqualTo("WEBHOOK_MASTER_KEY_MISSING"));
    }

    @Test
    void preventsDeletionWhenDestinationHasEventsOrEventTypes() {
        Destination dest = new Destination("orders-service", "Orders", DestinationMode.SIMULATED);
        when(repository.findByCodeForUpdate("orders-service")).thenReturn(Optional.of(dest));
        when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("orders-service")))
                .thenReturn(3, 1);

        assertThatThrownBy(() -> service.delete("orders-service"))
                .isInstanceOf(ApiException.class)
                .satisfies(ex -> {
                    ApiException api = (ApiException) ex;
                    assertThat(api.getStatus()).isEqualTo(HttpStatus.CONFLICT);
                    assertThat(api.getCode()).isEqualTo("DESTINATION_IN_USE");
                });
        verify(repository, never()).delete(org.mockito.ArgumentMatchers.any());
    }
}
