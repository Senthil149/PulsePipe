package com.pulsepipe.security;

import com.pulsepipe.config.PulsePipeProperties;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Optional;

@Service
public class JwtService {
    private static final Logger log = LoggerFactory.getLogger(JwtService.class);
    private static final String ISSUER = "pulsepipe";

    private final SecretKey key;
    private final Duration ttl;
    private final Clock clock;

    public JwtService(PulsePipeProperties props, Clock clock) {
        this.clock = clock;
        this.ttl = Duration.ofMinutes(props.security().jwtTtlMinutes());
        String secret = props.security().jwtSecret();
        if (secret == null || secret.isBlank()) {
            byte[] random = new byte[48];
            new SecureRandom().nextBytes(random);
            this.key = Keys.hmacShaKeyFor(random);
            log.warn("PULSEPIPE_JWT_SECRET is not set: using an ephemeral signing key. Tokens become invalid on restart.");
        } else {
            byte[] bytes = secret.getBytes(StandardCharsets.UTF_8);
            if (bytes.length < 32) {
                throw new IllegalStateException("PULSEPIPE_JWT_SECRET must be at least 32 bytes");
            }
            this.key = Keys.hmacShaKeyFor(bytes);
        }
    }

    public IssuedToken issue(String username, String role) {
        Instant now = clock.instant();
        Instant exp = now.plus(ttl);
        String token = Jwts.builder()
                .issuer(ISSUER)
                .subject(username)
                .claim("role", role)
                .issuedAt(Date.from(now))
                .expiration(Date.from(exp))
                .signWith(key)
                .compact();
        return new IssuedToken(token, exp);
    }

    public Optional<AuthPrincipal> parse(String token) {
        try {
            Claims claims = Jwts.parser().verifyWith(key).requireIssuer(ISSUER).build()
                    .parseSignedClaims(token).getPayload();
            String role = claims.get("role", String.class);
            if (role == null) {
                return Optional.empty();
            }
            return Optional.of(new AuthPrincipal(claims.getSubject(), role, AuthPrincipal.DEFAULT_TENANT, AuthPrincipal.Kind.USER));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    public record IssuedToken(String token, Instant expiresAt) {
    }
}
