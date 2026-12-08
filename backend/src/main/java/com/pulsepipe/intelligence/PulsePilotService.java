package com.pulsepipe.intelligence;

import com.pulsepipe.dto.OpsDtos;
import com.pulsepipe.entity.Incident;
import com.pulsepipe.analytics.AnalyticsService;
import com.pulsepipe.recovery.IncidentService;
import com.pulsepipe.recovery.PlaybookRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

/**
 * PulsePilot: deterministic, evidence-based failure intelligence over the attempt history.
 * It reads data and suggests playbooks; it never executes anything. Any recommendation that would
 * change state is marked {@code requiresApproval} and must go through the approval engine.
 */
@Service
public class PulsePilotService {
    private static final int MAX_ROWS = 20_000;

    private final JdbcTemplate jdbc;
    private final AnalyticsService analytics;
    private final IncidentService incidents;
    private final NarrativeGenerator narrator;

    public PulsePilotService(JdbcTemplate jdbc, AnalyticsService analytics, IncidentService incidents, NarrativeGenerator narrator) {
        this.jdbc = jdbc;
        this.analytics = analytics;
        this.incidents = incidents;
        this.narrator = narrator;
    }

    private record Row(Instant at, String category, String code, String message, long eventDbId, String destination,
                       String eventType, String status) {
    }

    @Transactional(readOnly = true)
    public PulsePilotDtos.Analysis analyze(int windowMinutes) {
        int window = Math.max(10, Math.min(windowMinutes, 7 * 24 * 60));
        Instant now = Instant.now();
        List<Row> rows = jdbc.query("""
                SELECT a.finished_at, a.failure_category, a.failure_code, a.error_message, e.id, e.destination,
                       e.event_type, e.status
                  FROM event_attempts a JOIN events e ON e.id = a.event_id
                 WHERE a.outcome = 'FAILURE' AND a.finished_at > now() - make_interval(mins => ?)
                 ORDER BY a.finished_at DESC LIMIT ?""",
                (rs, n) -> new Row(rs.getTimestamp(1).toInstant(), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getLong(5), rs.getString(6), rs.getString(7), rs.getString(8)), window, MAX_ROWS);

        int recentMinutes = Math.max(5, window / 6);
        Instant recentStart = now.minus(Duration.ofMinutes(recentMinutes));
        List<PulsePilotDtos.FailurePattern> patterns = buildPatterns(rows, window, recentMinutes, recentStart);

        Map<String, OpsDtos.CircuitDto> circuits = analytics.circuitStates().stream()
                .collect(Collectors.toMap(OpsDtos.CircuitDto::destination, c -> c));
        Map<String, Long> circuitOpens = new HashMap<>();
        jdbc.query("""
                SELECT entity_id, count(*) FROM audit_logs WHERE action = 'CIRCUIT_OPEN' AND created_at > now() - make_interval(mins => ?)
                 GROUP BY entity_id""", rs -> { circuitOpens.put(rs.getString(1), rs.getLong(2)); }, window);

        Map<String, Object> totals = jdbc.queryForMap("""
                SELECT count(*) total, count(*) FILTER (WHERE outcome = 'FAILURE') failures,
                       count(*) FILTER (WHERE outcome = 'FAILURE' AND finished_at > ?) recent_failures
                  FROM event_attempts WHERE finished_at > now() - make_interval(mins => ?)""",
                java.sql.Timestamp.from(recentStart), window);
        long totalAttempts = ((Number) totals.get("total")).longValue();
        long failures = ((Number) totals.get("failures")).longValue();
        long recentFailures = ((Number) totals.get("recent_failures")).longValue();

        List<PulsePilotDtos.Fact> facts = new ArrayList<>();
        facts.add(new PulsePilotDtos.Fact(totalAttempts + " processing attempt(s) in the last " + window + " minutes, "
                + failures + " failed" + (totalAttempts > 0 ? String.format(" (%.1f%%)", 100.0 * failures / totalAttempts) : "") + ".",
                Map.of("attempts", totalAttempts, "failures", failures, "windowMinutes", window)));
        circuits.values().stream().filter(c -> !"CLOSED".equals(c.state())).forEach(c -> facts.add(new PulsePilotDtos.Fact(
                "Circuit for " + c.destination() + " is " + c.state() + " with " + c.waitingEvents() + " event(s) waiting.",
                Map.of("destination", c.destination(), "state", c.state(), "waitingEvents", c.waitingEvents(),
                        "reason", Objects.toString(c.lastTransitionReason(), "")))));
        circuitOpens.forEach((dest, n) -> facts.add(new PulsePilotDtos.Fact(
                "Circuit for " + dest + " opened " + n + " time(s) in the window.", Map.of("destination", dest, "opens", n))));
        Long dlq = jdbc.queryForObject("SELECT count(*) FROM events WHERE status = 'DEAD_LETTER'", Long.class);
        Long quarantined = jdbc.queryForObject("SELECT count(*) FROM events WHERE status = 'QUARANTINED'", Long.class);
        facts.add(new PulsePilotDtos.Fact(dlq + " event(s) in the dead letter queue, " + quarantined + " quarantined.",
                Map.of("deadLetter", dlq, "quarantined", quarantined)));
        if (rows.size() >= MAX_ROWS) {
            facts.add(new PulsePilotDtos.Fact("Analysis limited to the most recent " + MAX_ROWS + " failures.", Map.of("limit", MAX_ROWS)));
        }

        List<PulsePilotDtos.Anomaly> anomalies = new ArrayList<>();
        double recentRate = recentFailures / (double) recentMinutes;
        double baselineRate = (failures - recentFailures) / (double) Math.max(1, window - recentMinutes);
        if (recentFailures >= 5 && (baselineRate == 0 ? recentFailures >= 10 : recentRate >= 3 * baselineRate)) {
            anomalies.add(new PulsePilotDtos.Anomaly("FAILURE_RATE_SPIKE", "all destinations",
                    String.format("failures rose to %.1f/min in the last %d min versus a baseline of %.1f/min.",
                            recentRate, recentMinutes, baselineRate), round(recentRate), round(baselineRate)));
        }
        patterns.stream().filter(p -> p.trend().startsWith("SPIKE")).forEach(p -> anomalies.add(new PulsePilotDtos.Anomaly(
                "PATTERN_SPIKE", p.destination() + " / " + p.failureCode(),
                String.format("%s at %s rose to %.1f/min (baseline %.1f/min).", p.failureCode(), p.destination(),
                        p.recentPerMinute(), p.baselinePerMinute()), p.recentPerMinute(), p.baselinePerMinute())));

        List<PulsePilotDtos.Hypothesis> hypotheses = new ArrayList<>();
        List<PulsePilotDtos.Recommendation> recs = new ArrayList<>();
        Set<String> handledDestinations = new HashSet<>();
        for (PulsePilotDtos.FailurePattern p : patterns.stream().limit(10).toList()) {
            hypothesize(p, circuitOpens.getOrDefault(p.destination(), 0L), hypotheses);
            recommend(p, circuits.get(p.destination()), circuitOpens.getOrDefault(p.destination(), 0L), now, recs, handledDestinations);
        }
        recs.sort(Comparator.comparingInt(r -> List.of("HIGH", "MEDIUM", "LOW", "INFO").indexOf(r.priority())));

        PulsePilotDtos.Analysis draft = new PulsePilotDtos.Analysis(now, window, null, narrator.source(), facts, patterns,
                anomalies, hypotheses, recs, DISCLAIMER);
        return new PulsePilotDtos.Analysis(now, window, narrator.narrate(draft), narrator.source(), facts, patterns,
                anomalies, hypotheses, recs, DISCLAIMER);
    }

    private static final String DISCLAIMER = "Facts are counted from the database. Suspected causes are hypotheses inferred by "
            + "deterministic rules and may be wrong. Recommendations are never executed automatically; actions that change "
            + "state require administrator approval.";

    private List<PulsePilotDtos.FailurePattern> buildPatterns(List<Row> rows, int window, int recentMinutes, Instant recentStart) {
        Map<String, List<Row>> groups = new LinkedHashMap<>();
        for (Row r : rows) {
            boolean permanent = "PERMANENT".equals(r.category());
            String normalized = ErrorNormalizer.normalize(r.message());
            String key = permanent
                    ? ErrorNormalizer.fingerprint("p", r.eventType(), r.code(), normalized)
                    : ErrorNormalizer.fingerprint("d", r.destination(), r.code(), normalized);
            groups.computeIfAbsent(key, k -> new ArrayList<>()).add(r);
        }
        List<PulsePilotDtos.FailurePattern> out = new ArrayList<>();
        groups.forEach((fp, list) -> {
            Row sample = list.get(0);
            Map<Long, String> statusByEvent = new HashMap<>();
            list.forEach(r -> statusByEvent.put(r.eventDbId(), r.status()));
            long recovered = statusByEvent.values().stream().filter("PROCESSED"::equals).count();
            long retrying = statusByEvent.values().stream().filter(s -> Set.of("PENDING", "RETRY_SCHEDULED", "PROCESSING").contains(s)).count();
            long dead = statusByEvent.values().stream().filter("DEAD_LETTER"::equals).count();
            long quarantined = statusByEvent.values().stream().filter("QUARANTINED"::equals).count();
            long failed = statusByEvent.values().stream().filter("FAILED"::equals).count();
            long recent = list.stream().filter(r -> r.at().isAfter(recentStart)).count();
            double recentRate = recent / (double) recentMinutes;
            double baseRate = (list.size() - recent) / (double) Math.max(1, window - recentMinutes);
            Instant first = list.get(list.size() - 1).at();
            Instant last = sample.at();
            String trend;
            if (recent == 0) {
                trend = "SUBSIDED";
            } else if (recent >= 5 && baseRate == 0 && first.isAfter(recentStart)) {
                trend = "SPIKE_NEW";
            } else if (recent >= 5 && recentRate >= 3 * baseRate) {
                trend = "SPIKE";
            } else if (recentRate > 1.5 * baseRate) {
                trend = "RISING";
            } else if (recentRate < 0.5 * baseRate) {
                trend = "DECLINING";
            } else {
                trend = "STABLE";
            }
            out.add(new PulsePilotDtos.FailurePattern(fp, sample.destination(), sample.code(), sample.category(),
                    ErrorNormalizer.normalize(sample.message()), sample.message(), list.size(), statusByEvent.size(),
                    list.stream().map(Row::eventType).distinct().sorted().toList(), first, last, round(recentRate),
                    round(baseRate), trend, new PulsePilotDtos.Outcomes(recovered, retrying, dead, quarantined, failed)));
        });
        out.sort(Comparator.comparingLong(PulsePilotDtos.FailurePattern::occurrences).reversed());
        return out;
    }

    private void hypothesize(PulsePilotDtos.FailurePattern p, long opens, List<PulsePilotDtos.Hypothesis> out) {
        switch (p.category()) {
            case "TRANSIENT" -> {
                List<String> ev = new ArrayList<>();
                ev.add(p.occurrences() + " " + p.failureCode() + " failure(s) on " + p.affectedEvents() + " event(s), all targeting " + p.destination());
                ev.add("All are TRANSIENT; no payload-related (4xx/validation) errors in this pattern");
                if (p.eventTypes().size() > 1) ev.add("Spans " + p.eventTypes().size() + " event types: " + String.join(", ", p.eventTypes()));
                if (opens > 0) ev.add("Circuit breaker opened " + opens + " time(s)");
                boolean strong = opens > 0 || p.eventTypes().size() > 1;
                String what = "NETWORK_TIMEOUT".equals(p.failureCode())
                        ? "Destination " + p.destination() + " is responding slower than the delivery timeout (degraded rather than down)."
                        : "Destination " + p.destination() + " was unavailable or overloaded; the events themselves are likely valid.";
                out.add(new PulsePilotDtos.Hypothesis(what, ev, strong ? "HIGH" : "MEDIUM"));
            }
            case "PERMANENT" -> out.add(new PulsePilotDtos.Hypothesis(
                    "The producer of " + String.join("/", p.eventTypes()) + " is sending payloads that violate the contract: \""
                            + p.normalizedMessage() + "\".",
                    List.of(p.occurrences() + " permanent failure(s) with the same normalised message",
                            p.outcomes().quarantined() + " event(s) quarantined, none recovered automatically"),
                    p.affectedEvents() >= 3 ? "HIGH" : "MEDIUM"));
            default -> out.add(new PulsePilotDtos.Hypothesis(
                    "An unrecognised failure mode at " + p.destination() + " (possibly an API/response format change).",
                    List.of(p.occurrences() + " UNKNOWN failure(s): \"" + p.normalizedMessage() + "\"",
                            "No classification rule matches this error"), "LOW"));
        }
    }

    private void recommend(PulsePilotDtos.FailurePattern p, OpsDtos.CircuitDto circuit, long opens, Instant now,
                           List<PulsePilotDtos.Recommendation> out, Set<String> handled) {
        String circuitState = circuit == null ? "CLOSED" : circuit.state();
        String id = p.fingerprint().substring(0, 12);
        switch (p.category()) {
            case "TRANSIENT" -> {
                if (!"CLOSED".equals(circuitState)) {
                    if (handled.add("hold:" + p.destination())) {
                        out.add(new PulsePilotDtos.Recommendation(id + "-hold", "Hold replays for " + p.destination() + " until its circuit closes",
                                PlaybookRegistry.DESTINATION_UNAVAILABLE, "Circuit is " + circuitState + "; replaying now would only add load. "
                                + "DESTINATION_RECOVERED will resume " + (circuit == null ? 0 : circuit.waitingEvents()) + " waiting event(s) automatically.",
                                "MEDIUM", false, "NONE", Map.of(), p.fingerprint()));
                    }
                } else if (p.outcomes().deadLettered() > 0 && handled.add("replay:" + p.destination() + p.failureCode())) {
                    boolean quiet = Duration.between(p.lastSeen(), now).toMinutes() >= 1;
                    out.add(new PulsePilotDtos.Recommendation(id + "-replay",
                            "Replay " + p.outcomes().deadLettered() + " dead-lettered event(s) for " + p.destination(),
                            PlaybookRegistry.DLQ_BULK_REPLAY,
                            "The failures were TRANSIENT (" + p.failureCode() + ") and the circuit for " + p.destination() + " is CLOSED"
                                    + (quiet ? " with no failures in the last minute" : "") + ". Replay keeps event ids, so the destination can de-duplicate.",
                            quiet ? "HIGH" : "MEDIUM", true, "REQUEST_BULK_REPLAY",
                            Map.of("status", "DEAD_LETTER", "destination", p.destination(), "failureCode", p.failureCode()), p.fingerprint()));
                } else if (p.outcomes().deadLettered() == 0 && p.outcomes().recovered() > 0) {
                    out.add(new PulsePilotDtos.Recommendation(id + "-ok", "No action: retries are recovering " + p.destination(),
                            PlaybookRegistry.NETWORK_TIMEOUT, p.outcomes().recovered() + " of " + p.affectedEvents()
                            + " affected event(s) already recovered via automatic retry; none dead-lettered.",
                            "INFO", false, "NONE", Map.of(), p.fingerprint()));
                }
                if (opens >= 3 && handled.add("flap:" + p.destination())) {
                    out.add(new PulsePilotDtos.Recommendation(id + "-flap", p.destination() + " is flapping – review circuit settings",
                            PlaybookRegistry.POLICY_CHANGE, "Circuit opened " + opens + " times in the window. A longer open duration "
                            + "reduces probe traffic to an unstable destination. Policy changes require approval.",
                            "MEDIUM", true, "REVIEW_POLICY", Map.of("destination", p.destination()), p.fingerprint()));
                }
            }
            case "PERMANENT" -> out.add(new PulsePilotDtos.Recommendation(id + "-fix",
                    "Fix the " + String.join("/", p.eventTypes()) + " payload contract, then replay " + p.outcomes().quarantined() + " quarantined event(s)",
                    PlaybookRegistry.INVALID_PAYLOAD, "Retrying cannot fix \"" + p.normalizedMessage() + "\". Correct the producer first; "
                    + "replaying before that would fail again.", p.outcomes().quarantined() >= 10 ? "HIGH" : "MEDIUM", true,
                    "REQUEST_BULK_REPLAY_AFTER_FIX", Map.of("status", "QUARANTINED", "eventType", p.eventTypes().get(0),
                    "failureCode", p.failureCode()), p.fingerprint()));
            default -> out.add(new PulsePilotDtos.Recommendation(id + "-investigate",
                    "Investigate unclassified errors at " + p.destination(), PlaybookRegistry.UNKNOWN_FAILURE,
                    p.occurrences() + " failure(s) did not match any classification rule. Add a rule so future occurrences get the right playbook.",
                    "MEDIUM", false, "NONE", Map.of(), p.fingerprint()));
        }
    }

    @Transactional(readOnly = true)
    public PulsePilotDtos.IncidentBriefing briefing(long incidentId) {
        Incident incident = incidents.get(incidentId);
        long minutes = Math.max(30, Duration.between(incident.getFirstSeenAt(), Instant.now()).toMinutes() + 5);
        PulsePilotDtos.Analysis a = analyze((int) Math.min(minutes, 7 * 24 * 60));
        Optional<PulsePilotDtos.FailurePattern> pattern = a.patterns().stream()
                .filter(p -> Objects.equals(p.destination(), incident.getDestination()) || incident.getDestination() == null)
                .filter(p -> incident.getEventType() == null || p.eventTypes().contains(incident.getEventType()))
                .filter(p -> incident.getFailureCode() == null || incident.getFailureCode().equals(p.failureCode())
                        || incident.getFingerprint() != null && incident.getTitle().contains("circuit"))
                .findFirst();
        List<PulsePilotDtos.Fact> facts = new ArrayList<>();
        facts.add(new PulsePilotDtos.Fact("Incident seen " + incident.getOccurrences() + " time(s) between "
                + incident.getFirstSeenAt() + " and " + incident.getLastSeenAt() + ".",
                Map.of("occurrences", incident.getOccurrences(), "severity", incident.getSeverity().name())));
        pattern.ifPresent(p -> facts.add(new PulsePilotDtos.Fact("Matching failure pattern: " + p.occurrences() + " failed attempt(s) on "
                + p.affectedEvents() + " event(s); recovered " + p.outcomes().recovered() + ", dead-lettered " + p.outcomes().deadLettered()
                + ", quarantined " + p.outcomes().quarantined() + ", still retrying " + p.outcomes().stillRetrying() + ".",
                Map.of("fingerprint", p.fingerprint(), "trend", p.trend()))));
        a.facts().stream().filter(f -> incident.getDestination() != null && f.statement().contains(incident.getDestination())).forEach(facts::add);
        String fp = pattern.map(PulsePilotDtos.FailurePattern::fingerprint).orElse("");
        List<PulsePilotDtos.Recommendation> recs = a.recommendations().stream()
                .filter(r -> r.patternFingerprint().equals(fp)).toList();
        List<PulsePilotDtos.Hypothesis> hyps = a.suspectedCauses().stream()
                .filter(h -> incident.getDestination() != null && h.statement().contains(incident.getDestination())
                        || incident.getEventType() != null && h.statement().contains(incident.getEventType())).toList();
        String narrative = incident.getSummary() + (pattern.isPresent()
                ? " Current trend: " + pattern.get().trend().toLowerCase() + "."
                : " No failures matching this incident in the analysed window; it may already be mitigated.");
        return new PulsePilotDtos.IncidentBriefing(incidentId, incident.getTitle(), narrative, facts, hyps, recs, pattern.orElse(null));
    }

    private static double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
