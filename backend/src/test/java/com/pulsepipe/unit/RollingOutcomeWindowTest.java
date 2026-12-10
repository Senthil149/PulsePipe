package com.pulsepipe.unit;

import com.pulsepipe.circuitbreaker.RollingOutcomeWindow;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RollingOutcomeWindowTest {

    @Test
    void appendsAndEvictsOldestOutcomesAtWindowCapacity() {
        String w = "";
        w = RollingOutcomeWindow.append(w, 4, true).outcomes();
        w = RollingOutcomeWindow.append(w, 4, true).outcomes();
        w = RollingOutcomeWindow.append(w, 4, false).outcomes();
        w = RollingOutcomeWindow.append(w, 4, false).outcomes();
        assertThat(w).isEqualTo("FFSS");

        RollingOutcomeWindow.Snapshot evicted = RollingOutcomeWindow.append(w, 4, false);
        assertThat(evicted.outcomes()).isEqualTo("FSSS");
        assertThat(evicted.calls()).isEqualTo(4);
        assertThat(evicted.failures()).isEqualTo(1);
        assertThat(evicted.failureRatePercent()).isEqualTo(25.0);
    }

    @Test
    void minimumSampleGuardPreventsEarlyOpening() {
        RollingOutcomeWindow.Snapshot small = new RollingOutcomeWindow.Snapshot("FFFFF", 5, 5);
        assertThat(small.failureRatePercent()).isEqualTo(100.0);
        assertThat(small.meetsThreshold(15, 50)).isFalse();

        RollingOutcomeWindow.Snapshot met = new RollingOutcomeWindow.Snapshot("FFFFFFFFFFSSSSS", 15, 10);
        assertThat(met.meetsThreshold(15, 50)).isTrue();
    }

    @Test
    void thresholdCrossingIsExactAtFiftyPercent() {
        RollingOutcomeWindow.Snapshot below = new RollingOutcomeWindow.Snapshot("F".repeat(9) + "S".repeat(11), 20, 9);
        assertThat(below.failureRatePercent()).isEqualTo(45.0);
        assertThat(below.meetsThreshold(15, 50)).isFalse();

        RollingOutcomeWindow.Snapshot exact = new RollingOutcomeWindow.Snapshot("F".repeat(10) + "S".repeat(10), 20, 10);
        assertThat(exact.failureRatePercent()).isEqualTo(50.0);
        assertThat(exact.meetsThreshold(15, 50)).isTrue();
    }

    @Test
    void rejectsInvalidWindowSize() {
        assertThatThrownBy(() -> RollingOutcomeWindow.append("", 0, true))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
