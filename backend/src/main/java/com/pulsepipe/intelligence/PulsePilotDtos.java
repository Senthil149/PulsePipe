package com.pulsepipe.intelligence;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * PulsePilot output. Every item is labelled by epistemic status:
 * FACT (counted from the database), SUSPECTED_CAUSE (a hypothesis with the evidence that supports it),
 * RECOMMENDATION (a playbook suggestion; never executed automatically).
 */
public final class PulsePilotDtos {
    private PulsePilotDtos() {
    }

    public record Outcomes(long recovered, long stillRetrying, long deadLettered, long quarantined, long failed) {
    }

    public record FailurePattern(String fingerprint, String destination, String failureCode, String category,
                                 String normalizedMessage, String sampleMessage, long occurrences, long affectedEvents,
                                 List<String> eventTypes, Instant firstSeen, Instant lastSeen, double recentPerMinute,
                                 double baselinePerMinute, String trend, Outcomes outcomes) {
    }

    public record Fact(String statement, Map<String, Object> evidence) {
    }

    public record Hypothesis(String statement, List<String> supportingEvidence, String confidence) {
    }

    public record Recommendation(String id, String title, String playbookCode, String rationale, String priority,
                                 boolean requiresApproval, String suggestedAction, Map<String, Object> actionParameters,
                                 String patternFingerprint) {
    }

    public record Anomaly(String kind, String subject, String description, double recentRate, double baselineRate) {
    }

    public record Analysis(Instant generatedAt, int windowMinutes, String narrative, String narrativeSource,
                           List<Fact> facts, List<FailurePattern> patterns, List<Anomaly> anomalies,
                           List<Hypothesis> suspectedCauses, List<Recommendation> recommendations,
                           String disclaimer) {
    }

    public record IncidentBriefing(long incidentId, String title, String narrative, List<Fact> facts,
                                   List<Hypothesis> suspectedCauses, List<Recommendation> recommendations,
                                   FailurePattern pattern) {
    }
}
