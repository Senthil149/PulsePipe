package com.pulsepipe.integration.webhook;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.dto.DestinationDtos;
import com.pulsepipe.entity.Destination;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.integration.*;
import com.pulsepipe.monitoring.PulsePipeMetrics;
import com.pulsepipe.repository.DestinationRepository;
import com.pulsepipe.util.Jsons;
import com.pulsepipe.util.Text;
import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.InetAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Outbound HTTP webhook delivery client built on Apache HttpClient 5 with connection-time
 * DNS pinning, disabled redirects, disabled automatic retries, HMAC-SHA256 request signing,
 * and bounded response-body reads.
 *
 * <p>No secrets, signatures, authorization headers, or complete event payloads are ever logged.
 */
@Component
public class WebhookDestinationClient implements DestinationClient {
    private static final Logger log = LoggerFactory.getLogger(WebhookDestinationClient.class);
    private static final String USER_AGENT = "PulsePipe-Webhook/1.0";
    private static final long MAX_TIMEOUT_MS = 15_000L;
    private static final Set<String> RESTRICTED_HEADERS = Set.of(
            "host", "content-type", "content-length", "connection", "transfer-encoding",
            "user-agent", "idempotency-key");

    private final DestinationRepository destinations;
    private final WebhookUrlValidator urlValidator;
    private final WebhookSecretCipher cipher;
    private final WebhookSigner signer;
    private final PulsePipeProperties props;
    private final PulsePipeMetrics metrics;
    private final CloseableHttpClient httpClient;

    public WebhookDestinationClient(DestinationRepository destinations,
                                    WebhookUrlValidator urlValidator,
                                    WebhookSecretCipher cipher,
                                    WebhookSigner signer,
                                    PulsePipeProperties props) {
        this(destinations, urlValidator, cipher, signer, props, null);
    }

    @Autowired
    public WebhookDestinationClient(DestinationRepository destinations,
                                    WebhookUrlValidator urlValidator,
                                    WebhookSecretCipher cipher,
                                    WebhookSigner signer,
                                    PulsePipeProperties props,
                                    @Nullable PulsePipeMetrics metrics) {
        this.destinations = destinations;
        this.urlValidator = urlValidator;
        this.cipher = cipher;
        this.signer = signer;
        this.props = props;
        this.metrics = metrics;

        DnsResolver pinningResolver = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                return urlValidator.resolveAndValidateForConnection(host);
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };

        int connectTimeoutMs = Math.min(5000, props.webhook().defaultTimeoutMs());
        ConnectionConfig connConfig = ConnectionConfig.custom()
                .setConnectTimeout(Timeout.ofMilliseconds(connectTimeoutMs))
                .build();
        PoolingHttpClientConnectionManager cm = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(pinningResolver)
                .setDefaultConnectionConfig(connConfig)
                .setMaxConnTotal(100)
                .setMaxConnPerRoute(20)
                .build();

        this.httpClient = HttpClients.custom()
                .setConnectionManager(cm)
                // Disable connection reuse so every delivery resolves and validates DNS fresh at connect time.
                .setConnectionReuseStrategy((request, response, context) -> false)
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .disableAuthCaching()
                .build();
    }

    @Override
    public DeliveryResult deliver(DeliveryRequest request) {
        Destination dest = destinations.findById(request.destination())
                .orElseThrow(() -> new DeliveryException(request.destination(), 404,
                        "Unknown destination '" + request.destination() + "'"));
        if (!dest.isEnabled()) {
            throw new DeliveryException(dest.getCode(), 403, "Destination '" + dest.getCode() + "' is disabled");
        }
        if (dest.getMode() != DestinationMode.WEBHOOK) {
            throw new DeliveryException(dest.getCode(), 400, "Destination '" + dest.getCode() + "' is not configured for WEBHOOK mode");
        }
        return executeWebhookRequest(dest, request, true);
    }

    /**
     * Executes a signed {@code PULSEPIPE_TEST} ping through the identical SSRF, DNS-pinning,
     * redirect-disabled, TLS-verified, and HMAC-signed delivery path without creating events
     * or altering circuit-breaker health.
     */
    public DestinationDtos.WebhookTestResponse sendTestPing(Destination dest) {
        long startNs = System.nanoTime();
        ObjectNode pingPayload = Jsons.object()
                .put("type", "PULSEPIPE_TEST")
                .put("destination", dest.getCode())
                .put("message", "PulsePipe webhook connectivity test");
        DeliveryRequest ping = new DeliveryRequest(dest.getCode(), UUID.randomUUID(), "PULSEPIPE_TEST", 1, pingPayload);
        try {
            DeliveryResult result = executeWebhookRequest(dest, ping, false);
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            return new DestinationDtos.WebhookTestResponse(
                    dest.getCode(), true, result.statusCode(), durationMs, sanitize(result.message(), 300));
        } catch (DeliveryException e) {
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            Integer statusCode = e.getMessage() != null && e.getMessage().startsWith("Webhook target blocked")
                    ? null
                    : e.getStatusCode();
            return new DestinationDtos.WebhookTestResponse(
                    dest.getCode(), false, statusCode, durationMs, sanitize(e.getMessage(), 300));
        } catch (DeliveryTimeoutException | DestinationConnectionException e) {
            long durationMs = (System.nanoTime() - startNs) / 1_000_000L;
            return new DestinationDtos.WebhookTestResponse(
                    dest.getCode(), false, null, durationMs, sanitize(e.getMessage(), 300));
        }
    }

    private DeliveryResult executeWebhookRequest(Destination dest, DeliveryRequest request, boolean recordMetrics) {
        final WebhookUrlValidator.ValidatedTarget target;
        try {
            target = urlValidator.validate(dest.getEndpointUrl());
        } catch (IllegalArgumentException e) {
            throw new DeliveryException(dest.getCode(), 400, "Webhook target blocked by security policy: " + e.getMessage());
        }

        if (dest.getSigningSecretEnc() == null || dest.getSigningSecretEnc().isBlank()) {
            throw new DeliveryException(dest.getCode(), 400, "Webhook destination '" + dest.getCode() + "' has no signing secret");
        }
        String currentSecret = cipher.decrypt(dest.getSigningSecretEnc());
        Instant now = Instant.now();
        String previousSecret = null;
        if (dest.getPreviousSecretEnc() != null && !dest.getPreviousSecretEnc().isBlank()
                && dest.getPreviousSecretExpiresAt() != null && now.isBefore(dest.getPreviousSecretExpiresAt())) {
            previousSecret = cipher.decrypt(dest.getPreviousSecretEnc());
        }

        ObjectNode envelope = Jsons.object();
        envelope.put("eventId", request.idempotencyKey().toString());
        envelope.put("eventType", request.eventType());
        envelope.put("destination", request.destination());
        envelope.put("attemptNumber", request.attemptNumber());
        envelope.put("timestamp", now.toString());
        envelope.set("payload", request.body());
        byte[] rawBytes = Jsons.write(envelope).getBytes(StandardCharsets.UTF_8);

        long tsSeconds = now.getEpochSecond();
        String signatureHeader = signer.signHeader(tsSeconds, request.idempotencyKey(), rawBytes,
                currentSecret, previousSecret, dest.getPreviousSecretExpiresAt(), now);

        long effectiveTimeoutMs = computeEffectiveTimeoutMs(dest.getTimeoutMs());
        HttpPost post = new HttpPost(target.uri());
        post.setConfig(RequestConfig.custom()
                .setConnectionRequestTimeout(Timeout.ofMilliseconds(effectiveTimeoutMs))
                .setResponseTimeout(Timeout.ofMilliseconds(effectiveTimeoutMs))
                .build());

        applyCustomHeaders(post, dest.getCustomHeaders());
        post.setHeader("User-Agent", USER_AGENT);
        post.setHeader("Idempotency-Key", request.idempotencyKey().toString());
        post.setHeader("X-PulsePipe-Event-Id", request.idempotencyKey().toString());
        post.setHeader("X-PulsePipe-Event-Type", request.eventType());
        post.setHeader("X-PulsePipe-Delivery-Attempt", String.valueOf(request.attemptNumber()));
        post.setHeader("X-PulsePipe-Timestamp", String.valueOf(tsSeconds));
        post.setHeader("X-PulsePipe-Signature", signatureHeader);
        post.setEntity(new ByteArrayEntity(rawBytes, ContentType.APPLICATION_JSON));

        try {
            return httpClient.execute(post, response -> {
                int status = response.getCode();
                if (recordMetrics) {
                    recordHttpStatusMetric(dest.getCode(), status);
                }
                String snippet = readBoundedSnippet(response.getEntity(), props.webhook().maxResponseBytes());
                if (status >= 200 && status < 300) {
                    return new DeliveryResult(status,
                            "HTTP " + status + " from " + dest.getCode() + (snippet.isBlank() ? "" : ": " + snippet),
                            false);
                }
                if (status >= 300 && status < 400) {
                    throw new DeliveryException(dest.getCode(), status,
                            "HTTP " + status + " redirect rejected (redirects disabled)");
                }
                throw new DeliveryException(dest.getCode(), status,
                        "HTTP " + status + " from " + dest.getCode() + (snippet.isBlank() ? "" : ": " + snippet));
            });
        } catch (DeliveryException e) {
            throw e;
        } catch (UnsafeWebhookTargetException e) {
            if (recordMetrics && metrics != null) metrics.recordWebhookHttpResponse(dest.getCode(), "policy_blocked");
            throw new DeliveryException(dest.getCode(), 400, "Webhook target blocked by SSRF policy: " + e.getMessage());
        } catch (SocketTimeoutException e) {
            if (recordMetrics && metrics != null) metrics.recordWebhookHttpResponse(dest.getCode(), "timeout");
            throw new DeliveryTimeoutException("Webhook request to " + dest.getCode() + " timed out after " + effectiveTimeoutMs + "ms");
        } catch (InterruptedIOException e) {
            post.abort();
            if (Thread.currentThread().isInterrupted()) {
                if (recordMetrics && metrics != null) metrics.recordWebhookHttpResponse(dest.getCode(), "timeout");
                throw new DeliveryTimeoutException("Webhook delivery to " + dest.getCode() + " interrupted on timeout");
            }
            if (recordMetrics && metrics != null) metrics.recordWebhookHttpResponse(dest.getCode(), "connection_error");
            throw new DestinationConnectionException("Webhook I/O interrupted for " + dest.getCode());
        } catch (IOException e) {
            if (recordMetrics && metrics != null) metrics.recordWebhookHttpResponse(dest.getCode(), "connection_error");
            throw new DestinationConnectionException("Webhook connection failed for " + dest.getCode() + ": " + e.getClass().getSimpleName());
        } finally {
            if (Thread.currentThread().isInterrupted()) {
                post.abort();
            }
        }
    }

    private void recordHttpStatusMetric(String destination, int status) {
        if (metrics == null) return;
        String cls = status >= 200 && status < 300 ? "2xx"
                : status >= 300 && status < 400 ? "3xx"
                : status >= 400 && status < 500 ? "4xx"
                : status >= 500 ? "5xx" : "other";
        metrics.recordWebhookHttpResponse(destination, cls);
    }

    long computeEffectiveTimeoutMs(int configuredTimeoutMs) {
        long leaseMs = props.worker().leaseSeconds() * 1000L;
        long overheadReserveMs = Math.min(2000L, Math.max(250L, leaseMs / 4));
        long maxSafeForLease = Math.max(250L, leaseMs - overheadReserveMs);
        long requested = configuredTimeoutMs > 0 ? configuredTimeoutMs : props.webhook().defaultTimeoutMs();
        return Math.max(250L, Math.min(requested, Math.min(MAX_TIMEOUT_MS, maxSafeForLease)));
    }

    private static void applyCustomHeaders(HttpPost post, JsonNode headers) {
        if (headers == null || !headers.isObject()) {
            return;
        }
        headers.properties().forEach(entry -> {
            String key = entry.getKey();
            if (key == null || key.isBlank() || entry.getValue() == null || !entry.getValue().isValueNode()) {
                return;
            }
            String lower = key.trim().toLowerCase(Locale.ROOT);
            if (RESTRICTED_HEADERS.contains(lower) || lower.startsWith("x-pulsepipe-")) {
                return;
            }
            post.setHeader(key.trim(), sanitize(entry.getValue().asText(""), 256));
        });
    }

    private static String readBoundedSnippet(HttpEntity entity, int maxBytes) throws IOException {
        if (entity == null) {
            return "";
        }
        int cap = Math.max(256, maxBytes);
        byte[] buf = new byte[cap + 1];
        int total = 0;
        try (InputStream in = entity.getContent()) {
            while (total < buf.length) {
                int read = in.read(buf, total, buf.length - total);
                if (read < 0) {
                    break;
                }
                total += read;
            }
        }
        boolean truncated = total > cap;
        int len = Math.min(total, cap);
        String raw = new String(buf, 0, len, StandardCharsets.UTF_8);
        String cleaned = sanitize(raw, 400);
        return truncated ? cleaned + "… (truncated)" : cleaned;
    }

    private static String sanitize(String value, int maxChars) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(value.length(), maxChars));
        for (int i = 0; i < value.length() && sb.length() < maxChars; i++) {
            char c = value.charAt(i);
            sb.append((c < 0x20 || c == 0x7F) ? ' ' : c);
        }
        return Text.truncate(sb.toString().trim(), maxChars);
    }

    @PreDestroy
    public void shutdown() {
        try {
            httpClient.close();
        } catch (IOException e) {
            log.debug("Error closing webhook HTTP client: {}", e.getMessage());
        }
    }
}
