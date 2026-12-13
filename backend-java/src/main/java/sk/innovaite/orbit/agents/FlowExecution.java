package sk.innovaite.orbit.agents;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

import java.util.List;

/**
 * Represents a single completed (or in-progress) execution of an agent flow window.
 *
 * <p>Each execution covers a specific time window [windowFrom, windowTo] of log/metric data
 * that was sent to the LLM for analysis or evaluated against conditions. The result captures
 * the findings.
 *
 * <p>Instances are kept in an in-memory ring-buffer per flow and streamed to the
 * frontend via SSE from {@link AgentFlowController}.
 *
 * <p>When the LLM context window is exceeded, the service adaptively shrinks the
 * effective window and creates sub-executions. The {@link #effectiveWindowSeconds}
 * field reflects the actual window size used, while {@link #configuredWindowSeconds}
 * reflects the original YAML configuration.
 */
@Data
@Builder(toBuilder = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class FlowExecution {

    public enum ExecutionStatus {
        /** Logs/metrics fetched, waiting for LLM response. */
        PENDING,
        /**
         * JUDGING flow is actively processing log entries.
         * {@link #currentStep} and {@link #totalSteps} carry the progress counter.
         */
        IN_PROGRESS,
        /** LLM responded – no anomalies found. */
        OK,
        /** LLM responded – anomalies/discrepancies detected. */
        ANOMALIES_FOUND,
        /** Execution failed (network error, LLM error, etc.). */
        ERROR,
        /** No log entries were found in the time window – LLM call skipped. */
        NO_LOGS,
        /**
         * All log lines in the window were suppressed by at least one configured
         * {@code log-exclusions} rule.  No LLM call was made and no Loki finding
         * entry was pushed.  The UI shows an "Exclusion!" badge.
         */
        EXCLUDED
    }

    /** Unique execution ID (UUID). */
    private String id;

    /** Name of the flow that produced this execution. */
    private String flowName;

    /** Human-readable description of the flow. */
    private String flowDescription;

    /**
     * Flow type: LLM, REGEX, or CONDITION.
     * Indicates whether this execution was produced by an LLM call, regex pattern matching,
     * or metric condition evaluation.
     */
    private String flowType;

    /**
     * Data source: LOKI, PROMETHEUS, TEMPO, or OPENSEARCH.
     * Indicates whether this execution fetched log entries, metric snapshots, traces or OpenSearch documents.
     */
    private String source;

    /** Start of the log/metric time window (ISO-8601). */
    private String windowFrom;

    /** End of the log/metric time window (ISO-8601). */
    private String windowTo;

    /** When this execution was triggered (ISO-8601). */
    private String executedAt;

    /** Epoch millis of executedAt – used for client-side sorting. */
    private long executedAtMillis;

    /** Number of log lines or metric series fetched for this window. */
    private int logLineCount;

    /** Current status of this execution. */
    private ExecutionStatus status;

    /** One-line summary from LLM or condition evaluator (populated after processing). */
    private String summary;

    /** Detailed findings from LLM or condition evaluator (populated after processing). */
    private List<Finding> findings;

    /** Error message if status == ERROR. */
    private String errorMessage;

    /**
     * Fully-qualified class name of the exception that caused this error, if available.
     * Null for synthetic error messages (e.g. config validation, context-window bookkeeping).
     */
    private String errorType;

    /**
     * The name of the LLM model that was used to process this execution.
     * Populated at the time the LLM call is made (captures the active model at that instant,
     * which may differ from the current active model if a failover occurred mid-execution).
     * Null for REGEX-type and CONDITION-type flows (no LLM call is made).
     */
    private String llmModel;

    /** How long the LLM call took in milliseconds. */
    private Long llmDurationMs;

    /**
     * The actual window size used for this execution in seconds.
     * May be smaller than {@link #configuredWindowSeconds} when the adaptive
     * window-shrinking mechanism is active due to context-window-exceeded errors.
     */
    private Long effectiveWindowSeconds;

    /**
     * The window size from the YAML configuration in seconds (windowMinutes * 60).
     * Used by the UI to show whether the flow is running in degraded (shrunk) mode.
     */
    private Long configuredWindowSeconds;

    /**
     * Whether at least one log line in this window was suppressed by a configured
     * {@code log-exclusions} rule.  True even when only some lines were excluded;
     * use {@link #status} == {@link ExecutionStatus#EXCLUDED} to detect total suppression
     * (i.e. every line was excluded and analysis was skipped entirely).
     */
    private boolean exclusionMatched;

    /**
     * Number of log lines that were removed from the data set by exclusion rules
     * before the analysis step ran.  Zero when no exclusion rules are configured or
     * when none of the rules matched anything in this window.
     */
    private int excludedLineCount;

    /**
     * Human-readable descriptions of the exclusion rules that fired in this window.
     * Each entry is "{match}:{pattern}" optionally followed by " – {reason}".
     * Shown in the UI tooltip next to the "Exclusion!" badge.
     * Null / empty when no exclusions matched.
     */
    private List<String> matchedExclusions;

    /**
     * The full prompt that was sent to the LLM (with log/metric content and window timestamps
     * substituted). Populated when the execution transitions to PENDING.
     */
    private String prompt;

    /**
     * The raw response received from the LLM.
     * Populated after the LLM call completes (status transitions from PENDING to OK/ANOMALIES_FOUND/ERROR).
     */
    private String llmResponse;

    /**
     * The JSON payload that was sent to Loki when reporting this execution.
     * Populated after a successful Loki push (only for ANOMALIES_FOUND executions).
     * Used by the UI to display the raw Loki payload for debugging.
     */
    private String lokiPayload;

    /**
     * Per-log-line judgment results (for JUDGING flows).
     * Each entry corresponds to one fetched log line and contains
     * the judgment prompt/response and comparison prompt/response for that line.
     */
    private List<JudgmentLogResult> judgmentLogResults;

    /**
     * Current step index (1-based) during an IN_PROGRESS JUDGING flow execution.
     * E.g. 2 means "processing entry 2 of totalSteps".
     * Null for non-JUDGING flows and when not yet started.
     */
    private Integer currentStep;

    /**
     * Total number of steps for the current JUDGING flow execution.
     * Equals the number of log entries fetched (judgmentLimit).
     * Null for non-JUDGING flows.
     */
    private Integer totalSteps;

    /**
     * Human-readable description of the current LLM retry attempt.
     * E.g. "LLM call failed, retry 1 of 3 – retrying in 2s…".
     * Null when no retry is in progress.
     */
    private String retryInfo;

    @Data
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class JudgmentLogResult {
        /** 1-based index label, e.g. "Log 1" */
        private String label;
        /** Original model that produced the log */
        private String originalModel;
        /** The messages sent to the verifier model */
        private String verifierPrompt;
        /** The verifier model's response */
        private String verifierResponse;
        /** The prompt sent to the judgment model */
        private String judgmentPrompt;
        /** The judgment model's response (similarity/judgment) */
        private String judgmentResponse;
        /** Similarity percentage extracted from judgment response */
        private Double similarityPercentage;
        /** OK or FAILURE */
        private String judgment;
    }

    /**
     * Whether the originating flow is a test/development flow.
     * Copied from {@code AgentFlowProperties.FlowConfig#isTest()} at execution time.
     * When {@code true}, the Loki reporter adds a {@code flow_test="true"} stream label
     * so that monitoring queries can easily exclude test-flow noise.
     */
    private boolean test;

    /**
     * The Loki log level to use when writing an ANOMALIES_FOUND entry.
     * Copied from the flow configuration at execution time.
     * Accepted values: debug, info, warn, error, critical.
     * Defaults to "warn" when not set.
     */
    private String lokiSeverity;

    /**
     * Custom message written to the Loki log body when ANOMALIES_FOUND.
     * Copied from the flow configuration at execution time.
     * When null or blank the default auto-generated message is used.
     */
    private String lokiMessage;

    /**
     * Formatted metric snapshot used for PROMETHEUS-sourced flows.
     * Contains one line per metric series: metricName{labels} = value.
     * Populated for both CONDITION and LLM flows when source == PROMETHEUS.
     */
    private String metricSnapshot;

    /**
     * Comma-separated list of Tempo trace IDs analyzed in this execution window.
     * Populated for TEMPO-sourced flows. Used by the Loki reporter to set the
     * traceId correlation field in the log body.
     */
    private String tempoTraceIds;

    /**
     * Comma-separated list of Tempo span IDs analyzed in this execution window.
     * Populated for TEMPO-sourced flows (spss-based search). Used by the Loki reporter
     * to set the spanId correlation field in the log body.
     */
    private String tempoSpanIds;

    /**
     * Per-span evaluation results from the LLM when the response is a JSON array
     * (TEMPO flows with lokiEntryPerSpan=true). Each element corresponds to one span
     * evaluated by the LLM. Used by AgentFlowLokiReporter to push one Loki entry per span.
     */
    private List<SpanResult> spanResults;

    // ── Nested types ──────────────────────────────────────────────────────────

    /**
     * A single finding from the LLM analysis, regex match, or condition evaluation.
     */
    @Data
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Finding {
        /** Severity level: critical, high, medium, low. */
        private String severity;
        /** Human-readable description of the finding. */
        private String description;
        /** Evidence snippet (log line, metric value, etc.) supporting the finding. */
        private String evidence;
    }

    /**
     * Per-span evaluation result from the LLM when the response is a JSON array.
     * Populated by {@code parseArrayLlmResponse()} in AgentFlowService.
     * Used by AgentFlowLokiReporter to push one Loki entry per span when
     * {@code lokiEntryPerSpan=true} is configured on the flow.
     */
    @Data
    @Builder
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class SpanResult {
        /** Tempo trace ID for this span. */
        private String traceId;
        /** Tempo span ID (hex) for this span. */
        private String spanId;
        /** LLM evaluation status for this span: ok or anomalies_found. */
        private String status;
        /** One-line summary for this span. */
        private String summary;
        /** Findings for this span (may be empty). */
        private List<Finding> findings;
    }
}
