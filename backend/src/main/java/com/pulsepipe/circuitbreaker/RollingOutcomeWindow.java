package com.pulsepipe.circuitbreaker;

/**
 * Pure, immutable rolling count-based outcome window backed by a chronological string of
 * {@code 'S'} (success) and {@code 'F'} (transient failure) characters.
 */
public final class RollingOutcomeWindow {
    private RollingOutcomeWindow() {
    }

    public record Snapshot(String outcomes, int calls, int failures) {
        public double failureRatePercent() {
            if (calls <= 0) {
                return 0.0;
            }
            return Math.round((failures * 1000.0) / calls) / 10.0;
        }

        public boolean meetsThreshold(int minimumCalls, int thresholdPercent) {
            if (calls < minimumCalls || calls <= 0) {
                return false;
            }
            return (long) failures * 100L >= (long) thresholdPercent * calls;
        }
    }

    public static Snapshot append(String existingOutcomes, int windowSize, boolean failure) {
        if (windowSize < 1) {
            throw new IllegalArgumentException("windowSize must be >= 1");
        }
        String base = existingOutcomes == null ? "" : existingOutcomes;
        String combined = base + (failure ? 'F' : 'S');
        if (combined.length() > windowSize) {
            combined = combined.substring(combined.length() - windowSize);
        }
        int failures = 0;
        for (int i = 0; i < combined.length(); i++) {
            if (combined.charAt(i) == 'F') {
                failures++;
            }
        }
        return new Snapshot(combined, combined.length(), failures);
    }
}
