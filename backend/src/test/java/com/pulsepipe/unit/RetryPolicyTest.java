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
    }

    @Test
    void rejectsInvalidConfiguration() {
        assertThatThrownBy(() -> new RetryPolicy(0, 10, 2, false, () -> 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(100, 10, 2, false, () -> 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new RetryPolicy(100, 1000, 0.5, false, () -> 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
