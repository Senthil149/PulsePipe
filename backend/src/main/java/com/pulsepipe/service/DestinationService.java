package com.pulsepipe.service;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.pulsepipe.audit.AuditService;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.dto.DestinationDtos;
import com.pulsepipe.dto.Mappers;
import com.pulsepipe.entity.Destination;
import com.pulsepipe.entity.DestinationMode;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.integration.DestinationRegistry;
import com.pulsepipe.integration.webhook.WebhookDestinationClient;
import com.pulsepipe.integration.webhook.WebhookSecretCipher;
import com.pulsepipe.integration.webhook.WebhookUrlValidator;
import com.pulsepipe.repository.DestinationRepository;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.util.Jsons;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.net.URI;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Manages destination lifecycle, signing secret generation/rotation, SSRF/header validation,
 * transactional circuit-breaker initialization, and sanitized audit logging.
 */
@Service
public class DestinationService {
    private static final String SECRET_WARNING = "Store this signing secret now; it will not be shown again.";
    private static final int MAX_CUSTOM_HEADERS = 20;
    private static final int MAX_HEADER_NAME_LEN = 64;
    private static final int MAX_HEADER_VALUE_LEN = 512;
    private static final Pattern HEADER_NAME_PATTERN = Pattern.compile("^[A-Za-z0-9!#$%&'*+.^_`|~-]+$");

    private static final Set<String> BLOCKED_HEADERS = Set.of(
            "authorization", "proxy-authorization", "cookie", "set-cookie",
            "www-authenticate", "proxy-authenticate",
            "x-api-key", "api-key", "apikey", "x-auth-token", "auth-token",
            "x-csrf-token", "x-xsrf-token", "x-secret", "x-secret-key", "x-access-token",
            "host", "content-type", "content-length", "connection", "keep-alive",
            "te", "trailer", "transfer-encoding", "upgrade",
            "user-agent", "idempotency-key", "forwarded", "via"
    );

    private static final List<String> CREDENTIAL_HEADER_FRAGMENTS = List.of(
            "secret", "password", "passwd", "credential", "token", "apikey", "api-key", "authorization"
    );

    private final DestinationRepository repository;
    private final DestinationRegistry registry;
    private final WebhookSecretCipher cipher;
    private final WebhookUrlValidator urlValidator;
    private final WebhookDestinationClient webhookClient;
    private final AuditService audit;
    private final JdbcTemplate jdbc;
    private final PulsePipeProperties props;
    private final SecureRandom random = new SecureRandom();

    public DestinationService(DestinationRepository repository,
                              DestinationRegistry registry,
                              WebhookSecretCipher cipher,
                              WebhookUrlValidator urlValidator,
                              WebhookDestinationClient webhookClient,
                              AuditService audit,
                              JdbcTemplate jdbc,
                              PulsePipeProperties props) {
        this.repository = repository;
        this.registry = registry;
        this.cipher = cipher;
        this.urlValidator = urlValidator;
        this.webhookClient = webhookClient;
        this.audit = audit;
        this.jdbc = jdbc;
        this.props = props;
    }

    public List<DestinationDtos.DestinationDto> list() {
        return registry.list();
    }

    public DestinationDtos.DestinationDto get(String code) {
        return registry.find(code)
                .orElseThrow(() -> ApiException.notFound("destination"));
    }

    @Transactional
    public DestinationDtos.DestinationSecretResponse create(DestinationDtos.CreateDestinationRequest req) {
        String code = req.code().trim();
        if (repository.existsById(code)) {
            throw ApiException.conflict("DESTINATION_EXISTS", "Destination '" + code + "' already exists");
        }

        int timeoutMs = req.timeoutMs() != null ? req.timeoutMs() : props.webhook().defaultTimeoutMs();
        validateTimeout(timeoutMs);

        if (req.mode() == DestinationMode.WEBHOOK) {
            requireMasterKey();
        }

        String endpointUrl = normalizeAndValidateUrl(req.mode(), req.endpointUrl());
        ObjectNode headersNode = validateAndNormalizeHeaders(req.customHeaders());
        boolean enabled = req.enabled() == null || req.enabled();
        String plaintextSecret = req.mode() == DestinationMode.WEBHOOK ? generateSigningSecret() : null;

        Instant now = Instant.now();
        String actor = CurrentActor.name();
        Destination dest = new Destination(code, req.name().trim(), req.mode());
        dest.setEndpointUrl(endpointUrl);
        dest.setTimeoutMs(timeoutMs);
        dest.setCustomHeaders(headersNode);
        dest.setEnabled(enabled);
        dest.setUpdatedAt(now);
        dest.setUpdatedBy(actor);
        if (plaintextSecret != null) {
            dest.setSigningSecretEnc(cipher.encrypt(plaintextSecret));
            dest.setSecretPrefix(secretPrefix(plaintextSecret));
        }

        Destination saved = repository.saveAndFlush(dest);
        jdbc.update("INSERT INTO circuit_breaker_states (destination) VALUES (?) ON CONFLICT (destination) DO NOTHING", code);

        audit.record(actor, "DESTINATION_CREATED", "DESTINATION", code, Map.of(
                "mode", saved.getMode().name(),
                "enabled", saved.isEnabled(),
                "timeoutMs", saved.getTimeoutMs(),
                "endpointHost", safeHost(saved.getEndpointUrl()),
                "headerKeys", headerKeys(headersNode),
                "hasSecret", plaintextSecret != null));

        refreshAfterCommit();
        return new DestinationDtos.DestinationSecretResponse(
                Mappers.destination(saved),
                plaintextSecret,
                plaintextSecret == null ? null : SECRET_WARNING);
    }

    @Transactional
    public DestinationDtos.DestinationSecretResponse update(String code, DestinationDtos.UpdateDestinationRequest req) {
        // Lock destination row FOR UPDATE so concurrent endpoint edits and secret rotations across instances never lose updates.
        Destination dest = repository.findByCodeForUpdate(code)
                .orElseThrow(() -> ApiException.notFound("destination"));

        DestinationMode previousMode = dest.getMode();
        String previousEndpoint = dest.getEndpointUrl();
        boolean previousEnabled = dest.isEnabled();

        int timeoutMs = req.timeoutMs() != null ? req.timeoutMs() : dest.getTimeoutMs();
        validateTimeout(timeoutMs);

        boolean needsFirstSecret = req.mode() == DestinationMode.WEBHOOK
                && (dest.getSigningSecretEnc() == null || dest.getSigningSecretEnc().isBlank());
        if (needsFirstSecret) {
            requireMasterKey();
        }

        String endpointUrl = normalizeAndValidateUrl(req.mode(), req.endpointUrl());
        ObjectNode headersNode = validateAndNormalizeHeaders(req.customHeaders());

        String newlyGeneratedSecret = null;
        if (needsFirstSecret) {
            newlyGeneratedSecret = generateSigningSecret();
            dest.setSigningSecretEnc(cipher.encrypt(newlyGeneratedSecret));
            dest.setSecretPrefix(secretPrefix(newlyGeneratedSecret));
        }
        if (req.mode() == DestinationMode.WEBHOOK && req.enabled()
                && (dest.getSigningSecretEnc() == null || dest.getSigningSecretEnc().isBlank())) {
            throw ApiException.unprocessable("WEBHOOK_SECRET_MISSING",
                    "Cannot enable WEBHOOK destination without a signing secret", List.of());
        }

        Instant now = Instant.now();
        String actor = CurrentActor.name();
        dest.setName(req.name().trim());
        dest.setMode(req.mode());
        dest.setEndpointUrl(endpointUrl);
        dest.setTimeoutMs(timeoutMs);
        dest.setCustomHeaders(headersNode);
        dest.setEnabled(req.enabled());
        dest.setUpdatedAt(now);
        dest.setUpdatedBy(actor);

        Destination saved = repository.saveAndFlush(dest);

        boolean endpointChanged = !Objects.equals(previousEndpoint, saved.getEndpointUrl());
        audit.record(actor, "DESTINATION_UPDATED", "DESTINATION", code, Map.of(
                "mode", saved.getMode().name(),
                "previousMode", previousMode.name(),
                "enabled", saved.isEnabled(),
                "previousEnabled", previousEnabled,
                "endpointChanged", endpointChanged,
                "timeoutMs", saved.getTimeoutMs(),
                "headerKeys", headerKeys(headersNode),
                "secretGenerated", newlyGeneratedSecret != null));

        if (previousMode != saved.getMode()) {
            audit.record(actor, "DESTINATION_MODE_CHANGED", "DESTINATION", code,
                    Map.of("from", previousMode.name(), "to", saved.getMode().name()));
        }
        if (endpointChanged) {
            audit.record(actor, "DESTINATION_ENDPOINT_CHANGED", "DESTINATION", code,
                    Map.of("host", safeHost(saved.getEndpointUrl())));
        }
        if (previousEnabled != saved.isEnabled()) {
            audit.record(actor, saved.isEnabled() ? "DESTINATION_ENABLED" : "DESTINATION_DISABLED",
                    "DESTINATION", code, Map.of("enabled", saved.isEnabled()));
        }

        refreshAfterCommit();
        return new DestinationDtos.DestinationSecretResponse(
                Mappers.destination(saved),
                newlyGeneratedSecret,
                newlyGeneratedSecret == null ? null : SECRET_WARNING);
    }

    @Transactional
    public DestinationDtos.RotateSecretResponse rotateSecret(String code) {
        // Lock destination row FOR UPDATE so a concurrent PUT cannot overwrite the newly rotated signing secret.
        Destination dest = repository.findByCodeForUpdate(code)
                .orElseThrow(() -> ApiException.notFound("destination"));
        if (dest.getMode() != DestinationMode.WEBHOOK) {
            throw ApiException.badRequest("NOT_WEBHOOK_DESTINATION",
                    "Secret rotation is only supported for WEBHOOK destinations");
        }
        requireMasterKey();

        Instant now = Instant.now();
        String actor = CurrentActor.name();
        String existingEnc = dest.getSigningSecretEnc();
        if (existingEnc != null && !existingEnc.isBlank()) {
            dest.setPreviousSecretEnc(existingEnc);
            dest.setPreviousSecretExpiresAt(now.plus(Duration.ofHours(props.webhook().secretGraceHours())));
        }

        String newSecret = generateSigningSecret();
        dest.setSigningSecretEnc(cipher.encrypt(newSecret));
        dest.setSecretPrefix(secretPrefix(newSecret));
        dest.setUpdatedAt(now);
        dest.setUpdatedBy(actor);

        Destination saved = repository.saveAndFlush(dest);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("secretPrefix", saved.getSecretPrefix());
        details.put("hasPreviousSecret", saved.getPreviousSecretEnc() != null);
        if (saved.getPreviousSecretExpiresAt() != null) {
            details.put("previousSecretExpiresAt", saved.getPreviousSecretExpiresAt().toString());
        }
        audit.record(actor, "WEBHOOK_SECRET_ROTATED", "DESTINATION", code, details);

        refreshAfterCommit();
        return new DestinationDtos.RotateSecretResponse(
                Mappers.destination(saved),
                newSecret,
                saved.getPreviousSecretExpiresAt(),
                SECRET_WARNING);
    }

    public DestinationDtos.WebhookTestResponse testWebhook(String code) {
        Destination dest = repository.findById(code)
                .orElseThrow(() -> ApiException.notFound("destination"));
        if (dest.getMode() != DestinationMode.WEBHOOK) {
            throw ApiException.badRequest("NOT_WEBHOOK_DESTINATION",
                    "Webhook test ping is only supported for WEBHOOK destinations");
        }
        if (dest.getEndpointUrl() == null || dest.getEndpointUrl().isBlank()) {
            throw ApiException.unprocessable("WEBHOOK_URL_MISSING",
                    "Webhook destination has no endpoint URL configured", List.of());
        }
        if (dest.getSigningSecretEnc() == null || dest.getSigningSecretEnc().isBlank()) {
            throw ApiException.unprocessable("WEBHOOK_SECRET_MISSING",
                    "Webhook destination has no signing secret configured", List.of());
        }
        requireMasterKey();

        DestinationDtos.WebhookTestResponse outcome = webhookClient.sendTestPing(dest);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("reachable", outcome.reachable());
        details.put("durationMs", outcome.durationMs());
        if (outcome.statusCode() != null) {
            details.put("statusCode", outcome.statusCode());
        }
        details.put("detail", outcome.detail() == null ? "" : outcome.detail());
        audit.record(CurrentActor.name(), "WEBHOOK_TESTED", "DESTINATION", code, details);
        return outcome;
    }

    /**
     * Prevents destructive deletion when a destination is referenced by existing events or event types;
     * callers should disable the destination instead.
     */
    @Transactional
    public void delete(String code) {
        Destination dest = repository.findByCodeForUpdate(code)
                .orElseThrow(() -> ApiException.notFound("destination"));
        Integer eventRefs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM events WHERE destination = ?", Integer.class, code);
        Integer typeRefs = jdbc.queryForObject(
                "SELECT COUNT(*) FROM event_types WHERE destination = ?", Integer.class, code);
        if ((eventRefs != null && eventRefs > 0) || (typeRefs != null && typeRefs > 0)) {
            throw ApiException.conflict("DESTINATION_IN_USE",
                    "Destination '" + code + "' is referenced by existing events or event types; disable it instead");
        }
        repository.delete(dest);
        refreshAfterCommit();
    }

    private void requireMasterKey() {
        if (!cipher.isConfigured()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "WEBHOOK_MASTER_KEY_MISSING",
                    "PULSEPIPE_WEBHOOK_MASTER_KEY is not configured; cannot encrypt or decrypt webhook signing secrets");
        }
    }

    private void validateTimeout(int timeoutMs) {
        if (timeoutMs < 500 || timeoutMs > 15_000) {
            throw ApiException.unprocessable("INVALID_TIMEOUT",
                    "Webhook timeout must be between 500 and 15000 ms",
                    List.of("timeoutMs must be between 500 and 15000"));
        }
    }

    private String normalizeAndValidateUrl(DestinationMode mode, String rawUrl) {
        String trimmed = rawUrl == null ? "" : rawUrl.trim();
        if (mode == DestinationMode.WEBHOOK) {
            if (trimmed.isEmpty()) {
                throw ApiException.unprocessable("WEBHOOK_URL_REQUIRED",
                        "WEBHOOK destinations require an endpointUrl",
                        List.of("endpointUrl is required for WEBHOOK mode"));
            }
            return validateUrl(trimmed);
        }
        if (trimmed.isEmpty()) {
            return null;
        }
        return validateUrl(trimmed);
    }

    private String validateUrl(String trimmedUrl) {
        try {
            return urlValidator.validate(trimmedUrl).uri().toString();
        } catch (IllegalArgumentException e) {
            throw ApiException.unprocessable("INVALID_WEBHOOK_URL",
                    "Invalid or unsafe webhook endpoint URL: " + e.getMessage(),
                    List.of("endpointUrl: " + e.getMessage()));
        }
    }

    private ObjectNode validateAndNormalizeHeaders(Map<String, String> rawHeaders) {
        ObjectNode node = Jsons.object();
        if (rawHeaders == null || rawHeaders.isEmpty()) {
            return node;
        }
        if (rawHeaders.size() > MAX_CUSTOM_HEADERS) {
            throw ApiException.unprocessable("INVALID_CUSTOM_HEADER",
                    "Too many custom headers (maximum " + MAX_CUSTOM_HEADERS + ")",
                    List.of("customHeaders exceeds maximum of " + MAX_CUSTOM_HEADERS));
        }

        for (Map.Entry<String, String> entry : rawHeaders.entrySet()) {
            String rawKey = entry.getKey();
            String rawVal = entry.getValue();
            if (rawKey == null || rawKey.isBlank()) {
                throw ApiException.unprocessable("INVALID_CUSTOM_HEADER",
                        "Custom header name cannot be blank", List.of("blank header name"));
            }
            if (containsControlOrCrlf(rawKey)) {
                throw ApiException.unprocessable("INVALID_CUSTOM_HEADER",
                        "Custom header name contains invalid control characters",
                        List.of("header name contains control or CRLF characters"));
            }
            String key = rawKey.trim();
            if (key.length() > MAX_HEADER_NAME_LEN || !HEADER_NAME_PATTERN.matcher(key).matches()) {
                throw ApiException.unprocessable("INVALID_CUSTOM_HEADER",
                        "Invalid custom header name '" + key + "'",
                        List.of("header '" + key + "' is not a valid HTTP header token"));
            }

            String lower = key.toLowerCase(Locale.ROOT);
            if (BLOCKED_HEADERS.contains(lower)
                    || lower.startsWith("x-pulsepipe-")
                    || lower.startsWith("x-forwarded-")
                    || containsCredentialFragment(lower)) {
                throw ApiException.unprocessable("FORBIDDEN_CUSTOM_HEADER",
                        "Header '" + key + "' is restricted and cannot be configured as a custom header",
                        List.of("restricted header: " + key));
            }

            if (rawVal == null) {
                throw ApiException.unprocessable("INVALID_CUSTOM_HEADER",
                        "Custom header value for '" + key + "' cannot be null",
                        List.of("header '" + key + "' value must be a string"));
            }
            if (containsControlOrCrlf(rawVal)) {
                throw ApiException.unprocessable("INVALID_CUSTOM_HEADER",
                        "Custom header value for '" + key + "' contains invalid control characters",
                        List.of("header '" + key + "' contains control or CRLF characters"));
            }
            String val = rawVal.trim();
            if (val.length() > MAX_HEADER_VALUE_LEN) {
                throw ApiException.unprocessable("INVALID_CUSTOM_HEADER",
                        "Custom header value for '" + key + "' exceeds " + MAX_HEADER_VALUE_LEN + " characters",
                        List.of("header '" + key + "' value too long"));
            }
            node.put(key, val);
        }
        return node;
    }

    private static boolean containsCredentialFragment(String lowerHeaderName) {
        for (String fragment : CREDENTIAL_HEADER_FRAGMENTS) {
            if (lowerHeaderName.contains(fragment)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsControlOrCrlf(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                return true;
            }
        }
        return false;
    }

    private static String safeHost(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            String host = URI.create(url).getHost();
            return host == null ? "" : host;
        } catch (IllegalArgumentException e) {
            return "";
        }
    }

    private static List<String> headerKeys(ObjectNode headersNode) {
        List<String> keys = new ArrayList<>();
        headersNode.fieldNames().forEachRemaining(keys::add);
        Collections.sort(keys);
        return keys;
    }

    private String generateSigningSecret() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return "whsec_" + HexFormat.of().formatHex(bytes);
    }

    private static String secretPrefix(String secret) {
        return secret.substring(0, Math.min(12, secret.length()));
    }

    private void refreshAfterCommit() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    registry.refresh();
                }
            });
        } else {
            registry.refresh();
        }
    }
}
