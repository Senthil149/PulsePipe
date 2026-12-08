package com.pulsepipe.intelligence;

/**
 * Turns a structured analysis into prose. The default implementation is a deterministic template.
 * An LLM-backed implementation could be plugged in here; it would only ever receive the aggregated
 * analysis (no raw payloads, no secrets), and its text would be labelled as AI-generated. It has no
 * path to executing recovery actions: recommendations are produced by rules, not by this interface.
 */
public interface NarrativeGenerator {
    String source();

    String narrate(PulsePilotDtos.Analysis analysisWithoutNarrative);
}
