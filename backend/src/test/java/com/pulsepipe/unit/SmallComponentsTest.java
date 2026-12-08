package com.pulsepipe.unit;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsepipe.config.PulsePipeProperties;
import com.pulsepipe.intelligence.ErrorNormalizer;
import com.pulsepipe.security.JwtService;
import com.pulsepipe.security.TokenBucketRateLimiter;
import com.pulsepipe.util.Hashing;
import com.pulsepipe.util.Jsons;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SmallComponentsTest {

    @Test
    void errorNormalizerGroupsMessagesThatDifferOnlyInData() {
        String a = ErrorNormalizer.normalize("No response from payments-gateway within 1500ms for 3f2a9c1e-1111-2222-3333-444455556666");
        String b = ErrorNormalizer.normalize("No response from payments-gateway within 1499ms for 9d8e7f6a-aaaa-bbbb-cccc-ddddeeeeffff");
        assertThat(a).isEqualTo(b).contains("<n>ms").contains("<id>");
        assertThat(ErrorNormalizer.normalize("Idempotency key 'abc' reused")).isEqualTo("idempotency key <value> reused");
        assertThat(ErrorNormalizer.normalize(null)).isEqualTo("<empty>");
        assertThat(ErrorNormalizer.fingerprint("a", "b")).hasSize(32).isEqualTo(ErrorNormalizer.fingerprint("a", "b"));
    }

    @Test
    void canonicalJsonHashIgnoresKeyOrder() throws Exception {
        ObjectMapper m = new ObjectMapper();
        String h1 = Hashing.sha256Hex(Jsons.canonical(m.readTree("{\"a\":1,\"b\":{\"y\":2,\"x\":1}}")));
        String h2 = Hashing.sha256Hex(Jsons.canonical(m.readTree("{\"b\":{\"x\":1,\"y\":2},\"a\":1}")));
        String h3 = Hashing.sha256Hex(Jsons.canonical(m.readTree("{\"a\":2,\"b\":{\"x\":1,\"y\":2}}")));
        assertThat(h1).isEqualTo(h2).isNotEqualTo(h3);
    }

    @Test
    void constantTimeEquals() {
        assertThat(Hashing.constantTimeEquals("abc", "abc")).isTrue();
        assertThat(Hashing.constantTimeEquals("abc", "abd")).isFalse();
        assertThat(Hashing.constantTimeEquals(null, "abd")).isFalse();
    }

    @Test
    void tokenBucketLimitsBursts() {
        TokenBucketRateLimiter limiter = new TokenBucketRateLimiter(3, 0.0001);
        assertThat(limiter.tryAcquire("k", 1)).isTrue();
        assertThat(limiter.tryAcquire("k", 1)).isTrue();
        assertThat(limiter.tryAcquire("k", 1)).isTrue();
        assertThat(limiter.tryAcquire("k", 1)).isFalse();
        assertThat(limiter.tryAcquire("other", 1)).isTrue();
    }

    @Test
    void jwtRoundTripAndRejection() {
        PulsePipeProperties props = new PulsePipeProperties(
                new PulsePipeProperties.Security("unit-test-secret-0123456789-abcdefghij", 60, List.of(), null, null, null),
                null, null, null, null, null, null, null, null);
        JwtService jwt = new JwtService(props, Clock.systemUTC());
        String token = jwt.issue("alice", "OPERATOR").token();
        assertThat(jwt.parse(token)).hasValueSatisfying(p -> {
            assertThat(p.name()).isEqualTo("alice");
            assertThat(p.role()).isEqualTo("OPERATOR");
        });
        assertThat(jwt.parse(token + "x")).isEmpty();
        assertThat(jwt.parse("garbage")).isEmpty();

        PulsePipeProperties other = new PulsePipeProperties(
                new PulsePipeProperties.Security("a-different-secret-0123456789-abcdefghij", 60, List.of(), null, null, null),
                null, null, null, null, null, null, null, null);
        assertThat(new JwtService(other, Clock.systemUTC()).parse(token)).isEmpty();
    }

    @Test
    void shortJwtSecretIsRejected() {
        PulsePipeProperties props = new PulsePipeProperties(
                new PulsePipeProperties.Security("short", 60, List.of(), null, null, null), null, null, null, null, null, null, null, null);
        assertThatThrownBy(() -> new JwtService(props, Clock.systemUTC())).isInstanceOf(IllegalStateException.class);
    }
}
