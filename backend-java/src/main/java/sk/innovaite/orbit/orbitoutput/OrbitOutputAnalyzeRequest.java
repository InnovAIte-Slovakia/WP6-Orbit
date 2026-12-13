package sk.innovaite.orbit.orbitoutput;

import java.util.List;

/**
 * Request body for the Orbit Output Analyze endpoint.
 *
 * <p>Accepts the log lines already retrieved by a previous search call
 * (as plain-text lines) and an optional user question / context, then
 * asks the LLM to produce a structured analysis report.
 *
 * <p>This allows the frontend to decouple the Loki search step from the
 * (potentially slow) LLM analysis step: the user can first run a plain
 * search, inspect the raw results, and only then trigger the LLM.
 */
public record OrbitOutputAnalyzeRequest(

        /**
         * Optional free-text question or context for the LLM.
         * May be blank – the LLM will still summarise whatever it finds.
         */
        String description,

        /**
         * The log lines to analyse, as returned by the search step.
         * Each entry is a plain-text line (timestamp + level + message).
         */
        List<String> logLines,

        /**
         * Human-readable summary of the filters that were applied during
         * the search (used to give the LLM context about what was searched).
         */
        String filterSummary,

        /**
         * ISO-8601 start of the search window (informational, passed to LLM).
         */
        String fromIso,

        /**
         * ISO-8601 end of the search window (informational, passed to LLM).
         */
        String toIso
) {}
