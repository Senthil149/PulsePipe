package com.pulsepipe.service;

import com.pulsepipe.audit.AuditService;
import com.pulsepipe.dto.Mappers;
import com.pulsepipe.dto.OpsDtos;
import com.pulsepipe.entity.ApiKey;
import com.pulsepipe.entity.User;
import com.pulsepipe.exception.ApiException;
import com.pulsepipe.repository.ApiKeyRepository;
import com.pulsepipe.repository.UserRepository;
import com.pulsepipe.security.AuthPrincipal;
import com.pulsepipe.security.CurrentActor;
import com.pulsepipe.util.Hashing;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * API keys look like {@code pp_<prefix>_<secret>}. Only the prefix (lookup) and a SHA-256 hash of the
 * whole key are stored. SHA-256 rather than BCrypt is deliberate: keys carry 192 bits of randomness, so
 * a slow hash adds no protection but would add latency to every ingestion request.
 */
@Service
public class ApiKeyService {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final ApiKeyRepository repository;
    private final UserRepository users;
    private final AuditService audit;

    public ApiKeyService(ApiKeyRepository repository, UserRepository users, AuditService audit) {
        this.repository = repository;
        this.users = users;
        this.audit = audit;
    }

    @Transactional
    public OpsDtos.CreatedApiKey create(String name, String tenantId) {
        String prefix = randomHex(4);
        String secret = randomHex(24);
        String plaintext = "pp_" + prefix + "_" + secret;
        User creator = CurrentActor.principal().flatMap(p -> users.findByUsername(p.name())).orElse(null);
        ApiKey key = repository.save(new ApiKey(name, prefix, Hashing.sha256Hex(plaintext), tenantId, creator));
        audit.record(CurrentActor.name(), "API_KEY_CREATED", "ApiKey", key.getId(),
                Map.of("name", name, "tenantId", tenantId, "prefix", prefix));
        return new OpsDtos.CreatedApiKey(Mappers.apiKey(key), plaintext,
                "Store this key now. PulsePipe keeps only a hash and cannot show it again.");
    }

    @Transactional
    public void revoke(Long id) {
        ApiKey key = repository.findById(id).orElseThrow(() -> ApiException.notFound("API key"));
        if (key.getRevokedAt() == null) {
            key.setRevokedAt(Instant.now());
            audit.record(CurrentActor.name(), "API_KEY_REVOKED", "ApiKey", id, Map.of("prefix", key.getKeyPrefix()));
        }
    }

    @Transactional(readOnly = true)
    public List<OpsDtos.ApiKeyDto> list() {
        return repository.findAllByOrderByCreatedAtDesc().stream().map(Mappers::apiKey).toList();
    }

    @Transactional
    public Optional<AuthPrincipal> authenticate(String plaintext) {
        String[] parts = plaintext.split("_");
        if (parts.length != 3 || !"pp".equals(parts[0])) {
            return Optional.empty();
        }
        return repository.findByKeyPrefix(parts[1])
                .filter(ApiKey::isActive)
                .filter(k -> Hashing.constantTimeEquals(k.getKeyHash(), Hashing.sha256Hex(plaintext)))
                .map(k -> {
                    Instant now = Instant.now();
                    if (k.getLastUsedAt() == null || Duration.between(k.getLastUsedAt(), now).toSeconds() > 60) {
                        k.setLastUsedAt(now); // throttled write: at most once a minute per key
                    }
                    return new AuthPrincipal(k.getKeyPrefix(), "INGEST", k.getTenantId(), AuthPrincipal.Kind.API_KEY);
                });
    }

    private static String randomHex(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return HexFormat.of().formatHex(b);
    }
}
