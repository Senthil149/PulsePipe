package com.pulsepipe.unit;

import com.pulsepipe.integration.webhook.WebhookSigner;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class WebhookSignerTest {
    private final WebhookSigner signer = new WebhookSigner();

    @Test
    void producesDeterministicHmacSha256OverTimestampEventIdAndRawUtf8Bytes() throws Exception {
        long ts = 1_765_432_100L;
        UUID eventId = UUID.fromString("11111111-2222-3333-4444-555555555555");
        byte[] rawBody = "{\"amount\":59.9,\"currency\":\"EUR\",\"note\":\"café\"}".getBytes(StandardCharsets.UTF_8);
        String secret = "whsec_test_secret_key_123";

        // Independent JCA computation of HMAC-SHA256(secret, "ts.eventId.rawBody")
        byte[] canonical = (ts + "." + eventId + "." + new String(rawBody, StandardCharsets.UTF_8))
                .getBytes(StandardCharsets.UTF_8);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expectedHex = HexFormat.of().formatHex(mac.doFinal(canonical));

        String actualHex = signer.computeHex(ts, eventId.toString(), rawBody, secret);
        assertThat(actualHex).isEqualTo(expectedHex).hasSize(64);

        String header = signer.signHeader(ts, eventId, rawBody, secret);
        assertThat(header).isEqualTo("t=" + ts + ",v1=" + expectedHex);

        Instant now = Instant.ofEpochSecond(ts + 10);
        assertThat(signer.verify(header, eventId.toString(), rawBody, secret, now, Duration.ofMinutes(5))).isTrue();
        assertThat(signer.verify(header, eventId.toString(), rawBody, "wrong-secret", now, Duration.ofMinutes(5))).isFalse();
        assertThat(signer.verify(header, eventId.toString(), "{\"tampered\":true}".getBytes(StandardCharsets.UTF_8),
                secret, now, Duration.ofMinutes(5))).isFalse();
        assertThat(signer.verify(header, eventId.toString(), rawBody, secret, Instant.ofEpochSecond(ts + 600), Duration.ofMinutes(5))).isFalse();
    }

    @Test
    void includesPreviousSecretOnlyWithinGracePeriod() {
        long ts = 1_765_432_100L;
        Instant now = Instant.ofEpochSecond(ts);
        UUID eventId = UUID.fromString("aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee");
        byte[] rawBody = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
        String current = "whsec_new_secret";
        String previous = "whsec_old_secret";

        Instant activeExpiry = now.plusSeconds(3600);
        String dualHeader = signer.signHeader(ts, eventId, rawBody, current, previous, activeExpiry, now);
        assertThat(dualHeader.split(",v1=")).hasSize(3); // t=..., v1=cur, v1=prev
        assertThat(signer.verify(dualHeader, eventId.toString(), rawBody, current, now, Duration.ofMinutes(5))).isTrue();
        assertThat(signer.verify(dualHeader, eventId.toString(), rawBody, previous, now, Duration.ofMinutes(5))).isTrue();

        Instant expired = now.minusSeconds(1);
        String singleHeader = signer.signHeader(ts, eventId, rawBody, current, previous, expired, now);
        assertThat(singleHeader.split(",v1=")).hasSize(2); // t=..., v1=cur only
        assertThat(signer.verify(singleHeader, eventId.toString(), rawBody, current, now, Duration.ofMinutes(5))).isTrue();
        assertThat(signer.verify(singleHeader, eventId.toString(), rawBody, previous, now, Duration.ofMinutes(5))).isFalse();
    }
}
