package com.pulsepipe.unit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.entity.Destination;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.integration.DeliveryException;
import com.pulsepipe.integration.DeliveryRequest;
import com.pulsepipe.integration.webhook.WebhookDestinationClient;
import com.pulsepipe.integration.webhook.WebhookSecretCipher;
import com.pulsepipe.integration.webhook.WebhookSigner;
import com.pulsepipe.integration.webhook.WebhookUrlValidator;
import com.pulsepipe.repository.DestinationRepository;
import com.pulsepipe.worker.DeliveryExecutor;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebhookDeliveryUnitTest {
    private static final String MASTER_KEY = Base64.getEncoder()
            .encodeToString("0123456789abcdef0123456789abcdef".getBytes(StandardCharsets.UTF_8));

    @Test
    void blocksDnsRebindingAtActualHttpClientConnectTime() throws Exception {
        AtomicInteger lookups = new AtomicInteger();
        WebhookUrlValidator validator = new WebhookUrlValidator(false, host -> {
            if (lookups.getAndIncrement() == 0) {
                return new InetAddress[]{InetAddress.getByAddress(host, new byte[]{93, (byte) 184, (byte) 216, 34})};
            }
            // Second lookup (at HttpClient connect time) rebinds to cloud metadata IP.
            return new InetAddress[]{InetAddress.getByAddress(host, new byte[]{(byte) 169, (byte) 254, (byte) 169, (byte) 254})};
        });

        WebhookSecretCipher cipher = new WebhookSecretCipher(MASTER_KEY);
        Destination dest = new Destination("orders-service", "Orders", DestinationMode.WEBHOOK);
        dest.setEndpointUrl("https://rebind.example.com/hook");
        dest.setTimeoutMs(1000);
        dest.setEnabled(true);
        dest.setSigningSecretEnc(cipher.encrypt("whsec_rebind_test"));

        DestinationRepository repo = mock(DestinationRepository.class);
        when(repo.findById("orders-service")).thenReturn(Optional.of(dest));

        PulsePipeProperties props = new PulsePipeProperties(
                null,
                new PulsePipeProperties.Worker(true, 4, 10, 250, 30, 1500, 5000),
                null, null, null, null, null, null, null,
                new PulsePipeProperties.Webhook(MASTER_KEY, 5000, 4096, 24, false));

        WebhookDestinationClient client = new WebhookDestinationClient(repo, validator, cipher, new WebhookSigner(), props);
        try {
            DeliveryRequest req = new DeliveryRequest("orders-service", UUID.randomUUID(), "ORDER_CREATED", 1,
                    new ObjectMapper().readTree("{\"orderId\":\"1\"}"));
            assertThatThrownBy(() -> client.deliver(req))
                    .isInstanceOf(DeliveryException.class)
                    .hasMessageContaining("SSRF");
            assertThat(lookups.get()).isGreaterThanOrEqualTo(2);
        } finally {
            client.shutdown();
        }
    }

    @Test
    void deliveryExecutorClampsTimeoutToMaxAndLeaseHeadroom() {
        PulsePipeProperties tightLease = new PulsePipeProperties(
                null,
                new PulsePipeProperties.Worker(true, 2, 10, 250, 3, 1500, 5000),
                null, null, null, null, null, null, null, null);
        DeliveryExecutor exec = new DeliveryExecutor(tightLease);
        try {
            // 3000ms lease -> 750ms headroom -> max safe timeout is 2250ms.
            assertThat(exec.clampToSafeTimeout(10_000)).isEqualTo(2250L);
            assertThat(exec.clampToSafeTimeout(1200)).isEqualTo(1200L);
        } finally {
            exec.shutdown();
        }

        PulsePipeProperties normalLease = new PulsePipeProperties(
                null,
                new PulsePipeProperties.Worker(true, 2, 10, 250, 30, 1500, 5000),
                null, null, null, null, null, null, null, null);
        DeliveryExecutor normalExec = new DeliveryExecutor(normalLease);
        try {
            // Clamped at configured max 15000ms.
            assertThat(normalExec.clampToSafeTimeout(25_000)).isEqualTo(15_000L);
        } finally {
            normalExec.shutdown();
        }
    }
}
