package sk.innovaite.orbit.agents;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * In-memory environment health summary computed from the log sources (services/projects)
 * whose logs have been read by the agent flows.
 *
 * <p>Each {@link LogSourceCard} represents one distinct log-producing service/project
 * (identified by its Loki stream labels such as {@code service}, {@code job}, {@code app}).
 * The card aggregates what the agents have observed about that service:
 * <ul>
 *   <li><b>vitality</b> – 0-100 score: 100 = alive and clean, drops with errors/anomalies/silence.</li>
 *   <li><b>state</b> – categorical label: ALIVE, NOISY, TROUBLED, SILENT, UNKNOWN.</li>
 *   <li><b>trend</b> – last ≤10 observation outcomes as a compact sparkline array.</li>
 *   <li><b>lastSeenAt</b> – ISO-8601 timestamp of the most recent log line from this service.</li>
 *   <li><b>totalLogLines</b> – total log lines observed from this service across all agent runs.</li>
 *   <li><b>errorLogLines</b> – log lines at ERROR/FATAL level.</li>
 *   <li><b>anomalyCount</b> – number of agent runs that found anomalies in this service's logs.</li>
 *   <li><b>lastFinding</b> – most recent finding description from an agent (or null).</li>
 *   <li><b>maxSeverityRecent</b> – highest severity seen recently (critical/high/medium/low).</li>
 *   <li><b>labels</b> – key Loki stream labels for this service (service, job, environment, etc.).</li>
 * </ul>
 */
@Data
@Builder
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EnvironmentHealthSummary {

    /** Ordered list of log-source health cards (one per discovered service). */
    private List<LogSourceCard> sources;

    /** ISO-8601 timestamp when this summary was computed. */
    private String computedAt;

    /** Total number of distinct log sources tracked. */
    private int totalSources;

    /** Number of sources currently in ALIVE state. */
    private int aliveCount;

    /** Number of sources currently in NOISY state (anomalies but alive). */
    private int noisyCount;

    /** Number of sources currently in TROUBLED state (errors or high anomaly rate). */
    private int troubledCount;

    /** Number of sources currently in SILENT state (no recent logs). */
    private int silentCount;

    // ── Per-log-source card ───────────────────────────────────────────────────

    @Data
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class LogSourceCard {

        /**
         * Primary identifier for this log source.
         * Derived from the most specific Loki stream label available:
         * service → job → app → container → (first label value).
         */
        private String sourceName;

        /**
         * Secondary label (e.g. environment, namespace, project).
         * Shown as a sub-label under the source name.
         */
        private String sourceContext;

        /**
         * Vitality score 0–100.
         * 100 = alive and clean, 0 = completely broken / silent.
         */
        private int vitality;

        /**
         * Categorical health state.
         * ALIVE | NOISY | TROUBLED | SILENT | UNKNOWN
         */
        private String state;

        /**
         * Error rate = errorLogLines / totalLogLines (0..1).
         * One of the two primary inputs used to classify state.
         * Null when no log lines have been observed yet.
         */
        private Double errorRate;

        /**
         * Anomaly rate = anomalyWindowCount / totalWindowCount (0..1).
         * One of the two primary inputs used to classify state.
         * Null when no analysis windows have run yet.
         */
        private Double anomalyRate;

        /**
         * Human-readable explanation of why this source is in its current state.
         * Examples: "TROUBLED: errorRate 0.41 > 0.30", "NOISY: vitality 65 < 70".
         */
        private String stateReason;

        /**
         * Compact trend array of the last ≤10 observation windows.
         * Each element is one of: "clean", "noisy", "troubled", "silent".
         * Ordered oldest → newest.
         */
        private List<String> trend;

        /** ISO-8601 timestamp of the most recent log line from this source. */
        private String lastSeenAt;

        /** Epoch millis of lastSeenAt – for client-side age calculation. */
        private long lastSeenAtMillis;

        /** ISO-8601 timestamp of the most recent anomaly finding for this source (null if none). */
        private String lastAnomalyAt;

        /** Total log lines observed from this source across all agent runs. */
        private long totalLogLines;

        /** Log lines at ERROR/FATAL level. */
        private long errorLogLines;

        /** Number of agent analysis windows that found anomalies in this source's logs. */
        private int anomalyWindowCount;

        /** Total number of agent analysis windows that included this source. */
        private int totalWindowCount;

        /** Most recent finding description from an agent (or null). */
        private String lastFinding;

        /** Name of the flow/agent that produced the last finding (null if none). */
        private String lastFindingFlow;

        /** Highest severity seen in recent findings (critical/high/medium/low or null). */
        private String maxSeverityRecent;

        /**
         * Most frequently occurring error message fingerprint observed for this source.
         * Null when no error lines have been seen yet.
         */
        private String topPattern;

        /**
         * How many times {@link #topPattern} has been observed.
         * Zero when no error lines have been seen yet.
         */
        private int topPatternCount;

        /**
         * Whether {@link #topPattern} matches the known-benign allowlist.
         * False when no pattern is present.
         */
        private boolean topPatternBenign;

        /** Key Loki stream labels for this source (service, job, environment, project, etc.). */
        private java.util.Map<String, String> labels;

        /** Flows that are actively observing this source. */
        private List<String> contributingFlows;
    }
}
