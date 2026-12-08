package com.pulsepipe.intelligence;

import org.springframework.stereotype.Component;

@Component
public class TemplateNarrativeGenerator implements NarrativeGenerator {

    @Override
    public String source() {
        return "DETERMINISTIC_TEMPLATE";
    }

    @Override
    public String narrate(PulsePilotDtos.Analysis a) {
        if (a.patterns().isEmpty()) {
            return "No failed processing attempts in the last " + a.windowMinutes() + " minutes. Nothing requires attention.";
        }
        StringBuilder sb = new StringBuilder();
        long total = a.patterns().stream().mapToLong(PulsePilotDtos.FailurePattern::occurrences).sum();
        PulsePilotDtos.FailurePattern top = a.patterns().get(0);
        sb.append("In the last ").append(a.windowMinutes()).append(" minutes PulsePipe recorded ").append(total)
                .append(" failed attempt(s) in ").append(a.patterns().size()).append(" distinct pattern(s). ");
        sb.append("The largest is ").append(top.failureCode()).append(" at ").append(top.destination())
                .append(" (").append(top.occurrences()).append(" occurrence(s) across ").append(top.affectedEvents())
                .append(" event(s)); of those events ").append(top.outcomes().recovered()).append(" recovered, ")
                .append(top.outcomes().deadLettered()).append(" were dead-lettered and ")
                .append(top.outcomes().stillRetrying()).append(" are still retrying. ");
        if (!a.anomalies().isEmpty()) {
            sb.append("Unusual increase detected: ").append(a.anomalies().get(0).description()).append(' ');
        }
        if (!a.suspectedCauses().isEmpty()) {
            sb.append("Suspected cause (not confirmed): ").append(a.suspectedCauses().get(0).statement()).append(' ');
        }
        if (!a.recommendations().isEmpty()) {
            sb.append("Top recommendation: ").append(a.recommendations().get(0).title()).append('.');
        }
        return sb.toString().trim();
    }
}
