package com.pulsepipe.integration.webhook;

import com.pulsepipe.util.Hashing;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Computes and verifies HMAC-SHA256 webhook signatures over the exact UTF-8 request bytes.
 *
 * <p>Canonical signing input: {@code "<timestamp>.<eventId>.<rawBody>"}.
 * Header format: {@code t=<unixSeconds>,v1=<hex>[,v1=<previousHex>]}.
 */
@Component
public class WebhookSigner {
    private static final String HMAC_SHA256 = "HmacSHA256";

    public String signHeader(long timestampEpochSeconds, UUID eventId, byte[] rawBody, String currentSecret) {
        return signHeader(timestampEpochSeconds, eventId.toString(), rawBody, currentSecret, null, null, Instant.EPOCH);
    }

    public String signHeader(long timestampEpochSeconds, UUID eventId, byte[] rawBody,
                             String currentSecret, String previousSecret, Instant previousSecretExpiresAt, Instant now) {
        return signHeader(timestampEpochSeconds, eventId.toString(), rawBody, currentSecret, previousSecret,
                previousSecretExpiresAt, now);
    }

    public String signHeader(long timestampEpochSeconds, String eventId, byte[] rawBody,
                             String currentSecret, String previousSecret, Instant previousSecretExpiresAt, Instant now) {
        if (currentSecret == null || currentSecret.isBlank()) {
            throw new IllegalArgumentException("Current webhook signing secret must not be blank");
        }
        StringBuilder header = new StringBuilder("t=").append(timestampEpochSeconds)
                .append(",v1=").append(computeHex(timestampEpochSeconds, eventId, rawBody, currentSecret));
        if (previousSecret != null && !previousSecret.isBlank()
                && previousSecretExpiresAt != null && now != null && now.isBefore(previousSecretExpiresAt)) {
            header.append(",v1=").append(computeHex(timestampEpochSeconds, eventId, rawBody, previousSecret));
        }
        return header.toString();
    }

    public String computeHex(long timestampEpochSeconds, String eventId, byte[] rawBody, String secret) {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("eventId must not be blank");
        }
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("secret must not be blank");
        }
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        byte[] prefix = (timestampEpochSeconds + "." + eventId + ".").getBytes(StandardCharsets.UTF_8);
        try {
            Mac mac = Mac.getInstance(HMAC_SHA256);
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256));
            mac.update(prefix);
            byte[] tag = mac.doFinal(body);
            return HexFormat.of().formatHex(tag);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    /**
     * Verifies a {@code X-PulsePipe-Signature} header using constant-time comparison and a
     * timestamp tolerance window.
     */
    public boolean verify(String signatureHeader, String eventId, byte[] rawBody, String secret,
                          Instant now, Duration tolerance) {
        if (signatureHeader == null || signatureHeader.isBlank() || secret == null || secret.isBlank()
                || now == null || tolerance == null) {
            return false;
        }
        Long timestamp = null;
        List<String> signatures = new ArrayList<>();
        for (String part : signatureHeader.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("t=")) {
                try {
                    timestamp = Long.parseLong(trimmed.substring(2));
                } catch (NumberFormatException e) {
                    return false;
                }
            } else if (trimmed.startsWith("v1=")) {
                String sig = trimmed.substring(3).trim();
                if (!sig.isEmpty()) {
                    signatures.add(sig.toLowerCase(Locale.ROOT));
                }
            }
        }
        if (timestamp == null || signatures.isEmpty()) {
            return false;
        }
        long ageSeconds = Math.abs(now.getEpochSecond() - timestamp);
        if (ageSeconds > tolerance.getSeconds()) {
            return false;
        }
        String expected = computeHex(timestamp, eventId, rawBody, secret);
        boolean matched = false;
        for (String candidate : signatures) {
            if (Hashing.constantTimeEquals(expected, candidate)) {
                matched = true;
            }
        }
        return matched;
    }
}
