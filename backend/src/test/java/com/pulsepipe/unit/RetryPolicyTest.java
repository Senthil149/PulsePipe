package com.pulsepipe.unit;

import com.pulsepipe.recovery.RetryPolicy;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RetryPolicyTest {

    @Test
    void exponentialWithoutJitter() {
        RetryPolicy p = new RetryPolicy(1000, 60_000, 2.0, false, () -> 0.5);
        assertThat(p.delayForRetry(1)).isEqualTo(1000);
        assertThat(p.delayForRetry(2)).isEqualTo(2000);
        assertThat(p.delayForRetry(3)).isEqualTo(4000);
        assertThat(p.delayForRetry(6)).isEqualTo(32_000);
    }

    @Test
    void cappedAtMaximum() {
        RetryPolicy p = new RetryPolicy(1000, 10_000, 2.0, false, () -> 0.5);
        assertThat(p.delayForRetry(10)).isEqualTo(10_000);
        assertThat(p.delayForRetry(1000)).isEqualTo(10_000); // no overflow
    }

    @Test
    void equalJitterStaysWithinHalfAndFull() {
        RetryPolicy low = new RetryPolicy(1000, 60_000, 2.0, true, () -> 0.0);
        RetryPolicy high = new RetryPolicy(1000, 60_000, 2.0, true, () -> 0.999999);
        assertThat(low.delayForRetry(3)).isEqualTo(2000);
        assertThat(high.delayForRetry(3)).isBetween(3999L, 4000L);

        // Out-of-range RNG values are clamped safely to [half, capped].
        RetryPolicy clampedLow = new RetryPolicy(1000, 60_000, 2.0, true, () -> -0.5);
        RetryPolicy clampedHigh = new RetryPolicy(1000, 60_000, 2.0, true, () -> 1.5);
        assertThat(clampedLow.delayForRetry(3)).isEqualTo(2000);
        assertThat(clampedHigh.delayForRetry(3)).isEqualTo(4000);
    }

    @Test
    void constantBackoffWhenMultiplierIsOne() {
        RetryPolicy p = new RetryPolicy(500, 5000, 1.0, false, () -> 0.5);
        assertThat(p.delayForRetry(1)).isEqualTo(500);
        assertThat(p.delayForRetry(5)).isEqualTo(500);
    }

    @Test
    void jitterAlwaysRemainsWithinBoundsAcrossAttempts() {
        RetryPolicy p = new RetryPolicy(100, 1600, 2.0, true, () -> 0.37);
        for (int attempt = 1; attempt <= 8; attempt++) {
            long capped = Math.min(1600L, 100L * (1L << Math.min(attempt - 1, 10)));
            assertThat(p.delayForRetry(attempt)).isBetween(capped / 2, capped);
        }
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new RetryPolicy(0, 10, 2, false, () -> 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(100, 10, 2, false, () -> 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(100, 1000, 0.5, false, () -> 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
