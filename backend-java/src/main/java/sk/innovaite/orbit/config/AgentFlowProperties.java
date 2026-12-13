package sk.innovaite.orbit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

/**
 * Configuration properties for agent flows – periodic log/metric analysis.
 *
 * <p>Each flow defines:
 * <ul>
 *   <li>A data source: LOKI (log queries) or PROMETHEUS (metric queries)</li>
 *   <li>A flow type: LLM (sends data to LLM for analysis), REGEX (applies regex patterns),
 *       or CONDITION (evaluates AND/OR metric threshold conditions)</li>
 *   <li>A time window (in minutes) for each analysis cycle</li>
 *   <li>An interval (in seconds) between consecutive cycles</li>
 *   <li>For LLM flows: an LLM prompt template with {logs}/{metrics}, {from}, {to} placeholders</li>
 *   <li>For REGEX flows: a list of regex patterns to match against log lines</li>
 *   <li>For CONDITION flows: a list of metric threshold conditions combined with AND/OR logic</li>
 * </ul>
 *
 * <p>Loaded from {@code application.yml} under the {@code agents} prefix.
 * Registered via {@code @EnableConfigurationProperties} in {@link OrbitApplication}.
 */
@Data
@ConfigurationProperties(prefix = "agents")
public class AgentFlowProperties {

    /**
     * Controls how the agent configuration is persisted between restarts.
     *
     * <ul>
     *   <li>{@code GIT} — AS-IS behaviour. agents.yml is loaded from the Git-sourced
     *       path ({@code /config/agents.yml} or {@code ./config/agents.yml}).
     *       UI edits are written back to that same file. If the file is mounted
     *       read-only (e.g. a Kubernetes ConfigMap) edits survive only until the
     *       next pod restart / Helm upgrade that re-seeds the file.</li>
     *   <li>{@code RUNTIME_PERSISTENCE} — UI edits are written to a separate,
     *       writable path ({@link #runtimePersistencePath}). On startup the app
     *       checks that path first; if found it takes precedence over the
     *       Git-sourced file. The Git source is never modified. Requires the
     *       runtime path to be backed by a writable volume (Docker named volume,
     *       Kubernetes PVC, or a writable host directory).</li>
     *   <li>{@code CONFIGMAP} — UI edits are written to a ConfigMap in the
     *       Kubernetes API ({@link #runtimeConfigMapName}) using the pod's
     *       ServiceAccount. On startup the app reads that ConfigMap first; if it
     *       does not exist it falls back to the Git-sourced file (first boot).
     *       The pod needs <b>no writable volume at all</b> — deploys become
     *       stateless (no PVC, no node pinning, no NFS client on workers,
     *       plain zero-downtime rolling updates). Requires a Role/RoleBinding
     *       granting get/create/update on the runtime ConfigMap; the Helm chart
     *       renders it automatically when this mode is active.</li>
     * </ul>
     */
    public enum PersistenceMode {
        /** Load and save through the Git-sourced config file (default). */
        GIT,
        /** Save UI edits to a separate writable path; load from it on restart. */
        RUNTIME_PERSISTENCE,
        /** Save UI edits to a ConfigMap via the Kubernetes API; load from it on restart. */
        CONFIGMAP
    }

    /**
     * Active persistence mode.
     * Can be overridden via the environment variable {@code AGENTS_PERSISTENCE_MODE}.
     */
    private PersistenceMode persistenceMode = PersistenceMode.GIT;

    /**
     * Writable path used when {@link #persistenceMode} is {@code RUNTIME_PERSISTENCE}.
     * The directory will be created automatically if it does not exist.
     * Defaults to {@code /data/orbit/runtime-agents.yml} via {@code application.yml};
     * can be overridden with the environment variable {@code AGENTS_RUNTIME_PERSISTENCE_PATH}.
     */
    private String runtimePersistencePath;

    /**
     * Name of the Kubernetes ConfigMap used when {@link #persistenceMode} is {@code CONFIGMAP}.
     * The YAML content is stored under the {@code runtime-agents.yml} key.
     * Defaults to {@code orbit-agents-runtime} via {@code application.yml};
     * can be overridden with the environment variable {@code AGENTS_RUNTIME_CONFIGMAP_NAME}.
     * Must match the name pinned in the Role rendered by the Helm chart.
     */
    private String runtimeConfigMapName = "orbit-agents-runtime";

    /** Master switch – set to false to disable all flows. */
    private boolean enabled = true;

    /**
     * Named flow groups for categorizing flows.
     * Groups are stored in the YAML file under {@code agents.flow-groups}.
     * Each flow can reference a group by its name via the {@code group} field.
     */
    private List<FlowGroup> flowGroups = new ArrayList<>();

    /** List of configured flows. */
    private List<FlowConfig> flows = new ArrayList<>();

    /**
     * A named category/group for flows.
     * Groups provide a high-level view and enable filtering in the UI.
     * Stored in the YAML file under {@code agents.flow-groups}.
     */
    @Data
    public static class FlowGroup {
        /** Unique name for this group (used as identifier). */
        private String name = "";

        /** Optional human-readable description. */
        private String description = "";

        /**
         * Optional display color in hex format (e.g. "#a78bfa").
         * Used for the group badge/chip in the UI.
         */
        private String color = "";
    }

    @Data
    public static class FlowConfig {

        /** Unique name for this flow (used as identifier in dashboard and Loki labels). */
        private String name = "unnamed-flow";

        /** Human-readable description shown in the dashboard. */
        private String description = "";

        /**
         * Optional group name this flow belongs to.
         * Must match the name of a group defined in {@code agents.flow-groups}.
         * Null or blank means the flow is ungrouped.
         */
        private String group;

        /**
         * Optional display color for this flow in hex format (e.g. "#2cdd2c").
         * When null the backend auto-assigns the first free color from the agent palette.
         * Mirrors the {@code color} field already present on {@link FlowGroup}.
         */
        private String color;

        /** Whether this individual flow is active. */
        private boolean enabled = true;

        /**
         * Whether this flow is a test/development flow.
         * When {@code true}, the Loki stream label {@code flow_test="true"} is added to
         * every push, allowing monitoring dashboards and LogQL queries to easily exclude
         * test-flow noise from production signal:
         * <pre>  {service_name="orbit-agent"} | flow_test != "true"</pre>
         * Test flows are still executed normally – this flag is purely a metadata marker.
         */
        private boolean test;

        /**
         * Flow execution type.
         * LLM: sends logs/metrics to the LLM for AI-powered analysis.
         * REGEX: applies pre-configured regex patterns to log lines (no LLM call).
         * CONDITION: evaluates AND/OR metric threshold conditions against Prometheus metrics.
         */
        private FlowType flowType = FlowType.LLM;

        /**
         * Data source type.
         * LOKI: fetch log entries using LogQL.
         * PROMETHEUS: fetch metric snapshots using PromQL.
         * TEMPO: fetch distributed traces using the Tempo search API.
         * OPENSEARCH: fetch log documents using an OpenSearch Query DSL fragment.
         * LLM_LOG: fetch LLM request/response pairs from PostgreSQL.
         */
        private DataSource source = DataSource.LOKI;

        /**
         * LogQL query used to fetch logs for this flow (used when source == LOKI).
         * service_name is the OTel resource attribute used by all OTel-instrumented apps
         * (litellm, etc.) and also set by Ashlin apps via AgentFlowLokiReporter.
         */
        private String logQuery = "{service_name=~\".+\"}";

        /**
         * PromQL query used to fetch metrics for this flow (used when source == PROMETHEUS).
         * Example: {__name__=~"litellm_proxy.*"}
         * Example: litellm_proxy_failed_requests_metric_total
         */
        private String promqlQuery = "";

        /**
         * Which Prometheus instance to query when source == PROMETHEUS.
         * "app"  – the application Prometheus (monitoring.prometheus, e.g. prometheus-app).
         * "infra" – the infrastructure Prometheus (monitoring.prometheus-infra, e.g. prometheus-infra).
         * Defaults to "app" for backward compatibility.
         */
        private String prometheusTarget = "app";

        /**
         * TraceQL query for Tempo trace search (used when source == TEMPO).
         * Passed as the {@code q=} parameter to the Tempo search API.
         * Leave blank to fetch all traces within the time window.
         * Example: {@code {resource.service.name="sydafa-generator"}}
         * Example: {@code {duration>2s}}
         */
        private String tempoQuery = "";

        /**
         * OpenSearch Query DSL fragment used when source == OPENSEARCH.
         * Must be a valid JSON object; it is wrapped in a {@code bool.must} clause together
         * with a {@code @timestamp} range filter for the analysis window.
         * Example: {@code {"match_all":{}}}
         * Example: {@code {"term":{"pan.pan_severity":"high"}}}
         * Blank means the {@code monitoring.opensearch.default-query} is used.
         */
        private String opensearchQuery = "";

        /**
         * OpenSearch index pattern used when source == OPENSEARCH.
         * Example: {@code logs-*-infra}
         * Blank means the {@code monitoring.opensearch.default-index} is used.
         */
        private String opensearchIndex = "";

        /**
         * Optional comma-separated list of dot-path glob patterns used to filter the raw
         * Tempo trace JSON before sending it to the LLM (used when source == TEMPO).
         *
         * <p>Each pattern is matched against the full dot-notation path of every JSON node
         * in the trace. Only nodes whose path matches at least one pattern are kept.
         * Array elements are represented as {@code *} in the path.
         *
         * <p>Wildcards:
         * <ul>
         *   <li>{@code *}  – matches any single path segment (no dots)</li>
         *   <li>{@code **} – matches any sequence of segments (including dots)</li>
         *   <li>{@code ?}  – matches any single character (no dot)</li>
         * </ul>
         *
         * <p>Examples:
         * <ul>
         *   <li>{@code batches.*.instrumentationLibrarySpans.*.spans.*.name}
         *       – keep only the span name field</li>
         *   <li>{@code batches.*.instrumentationLibrarySpans.*.spans.*.attributes}
         *       – keep the full attributes array of each span</li>
         *   <li>{@code batches.*.instrumentationLibrarySpans.*.spans.*}
         *       – keep all fields of every span</li>
         *   <li>{@code **.name, **.attributes}
         *       – keep any "name" or "attributes" field anywhere in the tree</li>
         * </ul>
         *
         * <p>Leave blank (default) to send the full raw trace JSON without filtering.
         */
        private String tempoJsonFilter = "";

        /**
         * Controls which spans are sent to the LLM for TEMPO-sourced flows.
         * ALL_SPANS    – every span fetched in the window is sent (default).
         * RANDOM_SPANS – a random sample of {@link #tempoRandomSpanCount} spans is sent.
         *
         * <p>Random sampling is useful when the window contains many spans and you only
         * want to send a representative subset to the LLM to reduce token usage.
         */
        private TempoSpanMode tempoSpanMode = TempoSpanMode.ALL_SPANS;

        /**
         * Number of spans to randomly sample when {@link #tempoSpanMode} is RANDOM_SPANS.
         * Ignored when tempoSpanMode is ALL_SPANS.
         * Must be >= 1. Defaults to 10.
         */
        private int tempoRandomSpanCount = 10;

        /**
         * Number of log entries to judge when source == LLM_LOG.
         */
        private int judgmentLimit = 5;

        /**
         * User-defined SQL WHERE clause fragment for LLM_LOG_JS flows.
         * This is appended to the base query against orbit_llm_logs.
         * Example: {@code model = 'gemma'} or {@code model LIKE 'gemma%'}
         * Leave blank to fetch all recent records (no additional filter).
         */
        private String sqlQuery = "";

        /**
         * How many days back to look when querying orbit_llm_logs.
         * Defaults to 7.
         */
        private int sqlLookbackDays = 7;

        /**
         * Name of the LLM model to use as the verifier model when flowType == JUDGING.
         */
        private String verifierModel;

        /**
         * Name of the LLM model to use for judgment (comparison) when flowType == JUDGING.
         */
        private String judgmentModel;

        /**
         * Judgment mode for JUDGING flows.
         * Accepted values:
         *   "LLM" – use the judgment LLM model + prompt (default, existing behaviour).
         *   "JS"  – use a deterministic JavaScript script for judgment.
         * Defaults to "LLM".
         */
        private String judgmentMode = "LLM";

        /**
         * JavaScript script used when judgmentMode == "JS" (flowType == JUDGING).
         * Two string variables are injected into the script scope:
         *   origModelOutput    – the original response text from the LLM log
         *   verifierModelOutput – the verifier model's response text
         * The script must return a JS object with:
         *   similarity_percentage : number  0–100  (>= 95 is treated as OK)
         *   judgment              : string  "OK" | "FAILURE"
         *   summary               : string  one-line human-readable result (shown in UI)
         *   findings              : Array   optional [{severity, description, evidence}]
         */
        private String judgmentScript;

        /**
         * Prompt template sent to the verifier model for each LLM log entry (flowType == JUDGING).
         * Placeholders:
         *   {request}  – the original messages array from the LLM log (JSON)
         */
        private String verifierPrompt =
                "You are a verifier LLM model. You will receive the original messages sent to an LLM. " +
                "Respond to the last user message as if you were the LLM.\n\n" +
                "Messages:\n{request}\n\nProvide your response:";

        /**
         * Prompt template sent to the judgment model for each LLM log entry (flowType == JUDGING).
         * Placeholders:
         *   {request}           – the original messages array from the LLM log (JSON)
         *   {originalResponse}  – the original response text from the LLM log
         *   {verifierResponse}  – the response produced by the verifier model
         *   {caseIndex}         – 0-based index of the current test case
         */
        private String judgmentPrompt =
                "Compare original LLM response with verifier model response for this test case.\n" +
                "Evaluate semantic similarity and equivalence.\n" +
                "Return your judgment as JSON with this format:\n" +
                "{\n" +
                "  \"similarity_percentage\": 0-100,\n" +
                "  \"judgment\": \"OK\" or \"FAILURE\",\n" +
                "  \"reason\": \"brief explanation\"\n" +
                "}\n" +
                "Use similarity_percentage >= 95 to judge as \"OK\".\n" +
                "---\n\n" +
                "=== Test Case {caseIndex} ===\n" +
                "Original request:\n{request}\n\n" +
                "Original response (from log):\n{originalResponse}\n\n" +
                "Verifier model response:\n{verifierResponse}\n\n" +
                "Evaluate semantic similarity between responses.\n";

        /**
         * Size of the analysis time window in minutes.
         * Each cycle fetches logs/metrics from [lastExecuted, lastExecuted + windowMinutes].
         */
        private int windowMinutes = 5;

        /**
         * How often (in seconds) to trigger a new analysis cycle.
         * Should be >= windowMinutes * 60 to avoid overlapping windows.
         */
        private int intervalSeconds = 300;

        /** Maximum number of log lines to include in the LLM prompt or regex scan. */
        private int maxLines = 200;

        /**
         * Optional LLM model override for this flow (used only when flowType == LLM).
         * When set, this model is used instead of the global active/primary model.
         * If the specified model is DOWN, the system falls back to the global active model.
         * When null or blank, the global active model is used (default behaviour).
         */
        private String llmModel;

        /**
         * Severity level to use when writing a Loki entry for this flow on ANOMALIES_FOUND.
         * Accepted values: debug, info, warn, error, critical.
         * Defaults to "warn" (previous hard-coded behaviour).
         */
        private String lokiSeverity = "warn";

        /**
         * Custom message written to the Loki log body when ANOMALIES_FOUND.
         * When null or blank the default auto-generated message is used:
         * "Anomalies found in {SOURCE} analysis for flow '{name}'".
         */
        private String lokiMessage;

        /**
         * When true and the LLM returns a JSON array (per-span evaluation from TEMPO flows),
         * one separate Loki log entry is pushed per span result instead of a single aggregated entry.
         * Only effective for TEMPO-sourced LLM flows that return a JSON array response.
         * Defaults to false (single aggregated Loki entry).
         */
        private boolean lokiEntryPerSpan;

        /**
         * LLM prompt template (used only when flowType == LLM).
         * Placeholders:
         *   {logs}    – log content (when source == LOKI)
         *   {metrics} – metric snapshot (when source == PROMETHEUS)
         *   {from}    – window start ISO-8601
         *   {to}      – window end ISO-8601
         */
        private String prompt = """
                You are an expert SRE analyzing application logs.
                Analyze the following log entries from {from} to {to} and identify anomalies.
                
                Respond in JSON:
                {"status":"ok"|"anomalies_found","summary":"brief summary","findings":[{"severity":"critical|high|medium|low","description":"...","evidence":"..."}]}
                
                If nothing notable: {"status":"ok","summary":"No anomalies detected","findings":[]}
                
                LOG ENTRIES:
                {logs}
                """;

        /**
         * JavaScript script for deterministic analysis (used only when flowType == JS).
         *
         * <p>The script receives a {@code context} variable containing the filtered Tempo JSON
         * (or log/metric data) and must return a JSON object with the following structure:
         * <pre>
         * {
         *   "status": "ok" | "anomalies_found",
         *   "summary": "brief one-line summary",
         *   "findings": [
         *     {
         *       "severity": "critical|high|medium|low",
         *       "description": "what was found",
         *       "evidence": "relevant data snippet"
         *     }
         *   ]
         * }
         * </pre>
         *
         * <p>The script is evaluated using the Java Scripting API (Nashorn/GraalVM JS engine).
         * The last expression value or a {@code return} statement result is used as the output.
         */
        private String jsScript = "";

        /**
         * Optional list of log-line exclusion rules for LOKI-sourced flows.
         *
         * <p>Each rule describes a known-benign log pattern that should be silently
         * dropped <em>before</em> any analysis (LLM call, regex scan, etc.) takes place.
         * This is the structured, self-documenting alternative to embedding raw LogQL
         * {@code !=} / {@code !~} filters directly in {@link #logQuery}.
         *
         * <p>When at least one rule is configured, every log line returned by Loki is
         * tested against all rules in order.  A line is excluded when <em>any</em> rule
         * matches it.  The set of matched rule names is recorded on the resulting
         * {@link sk.innovaite.orbit.agents.FlowExecution} so that the UI can surface an
         * "Exclusion!" badge without losing traceability.
         *
         * <p>Semantics of {@link LogExclusion#match}:
         * <ul>
         *   <li>{@code equals}   – the log line message must be exactly equal to {@link LogExclusion#pattern}</li>
         *   <li>{@code contains} – the log line message must contain the literal string {@link LogExclusion#pattern}</li>
         * </ul>
         *
         * <p>Only applies when {@link #source} is {@code LOKI}.
         * Ignored for PROMETHEUS, TEMPO, and LLM_LOG sources.
         */
        private List<LogExclusion> logExclusions = new ArrayList<>();

        /**
         * List of regex patterns to apply when flowType == REGEX.
         * Each pattern is applied to every log line; matching lines are reported as findings.
         */
        private List<RegexPattern> regexPatterns = new ArrayList<>();

        /**
         * List of metric threshold conditions to evaluate when flowType == CONDITION.
         * Each condition checks a specific metric against a threshold value.
         */
        private List<MetricCondition> conditions = new ArrayList<>();

        /**
         * Logic to combine multiple conditions when flowType == CONDITION.
         * AND: all conditions must be met to raise a HIT.
         * OR: any single condition being met raises a HIT.
         */
        private ConditionLogic conditionLogic = ConditionLogic.AND;

        /**
         * Minimum number of minutes between consecutive Loki pushes for CONDITION flows
         * when the alert fingerprint has not changed (i.e. the same set of series is
         * still firing the same condition).
         *
         * <p>Purpose: prevent Loki flood for persistent faults (e.g. a node that has
         * been down for hours). A Loki entry is always pushed on the first HIT and on
         * every state change (new series firing, previously-firing series recovering).
         * Reminder pushes are sent at most once per this interval while the state is
         * unchanged.
         *
         * <p>Set to 0 to disable suppression (every interval produces a Loki push,
         * which was the original behaviour).
         *
         * <p>Default: 15 minutes.
         */
        private int conditionAlertCooldownMinutes = 15;
    }

    /**
     * A single regex pattern configuration for REGEX-type flows.
     */
    @Data
    public static class RegexPattern {
        /** Human-readable label for this pattern (shown in findings). */
        private String name = "unnamed-pattern";

        /** The Java regex pattern string. */
        private String pattern = "";

        /** Severity to assign when this pattern matches: critical, high, medium, low. */
        private String severity = "high";

        /** Human-readable description of what this pattern detects. */
        private String description = "";
    }

    /**
     * A single log-line exclusion rule for LOKI-sourced flows.
     *
     * <p>Exclusions are evaluated on every log entry returned by Loki before any
     * analysis step (LLM / REGEX / JS / CONDITION).  A matching line is silently
     * dropped from the analysis data set.  When all lines in a window are excluded
     * the execution is marked as {@code EXCLUDED} and no Loki finding entry is pushed.
     *
     * <p>Use the optional {@link #reason} field to document <em>why</em> the exclusion
     * exists – e.g. a ticket/issue reference – so future maintainers know whether the
     * rule is still needed.
     */
    @Data
    public static class LogExclusion {

        /**
         * Matching mode.
         * {@code equals}   – exact full-message equality (case-sensitive).
         * {@code contains} – substring match (case-sensitive).
         */
        private MatchType match = MatchType.CONTAINS;

        /**
         * The string to test against the log line message.
         * Interpreted as an exact string or substring depending on {@link #match}.
         */
        private String pattern = "";

        /**
         * Optional human-readable explanation of why this exclusion exists.
         * Examples: "Known Gitaly regression – gitlab-org/gitaly#6986",
         *           "Temporary until TICKET-123 is resolved".
         * Shown in the UI tooltip next to the 'Exclusion!' badge.
         */
        private String reason = "";
    }

    /**
     * Matching mode for a {@link LogExclusion} rule.
     */
    public enum MatchType {
        /** Log message must equal the pattern exactly (case-sensitive). */
        EQUALS,
        /** Log message must contain the pattern as a substring (case-sensitive). */
        CONTAINS
    }

    /**
     * A single metric threshold condition for CONDITION-type flows.
     * Evaluates: metric_value OPERATOR threshold (optionally filtered by labels).
     */
    @Data
    public static class MetricCondition {
        /** Human-readable label for this condition (shown in findings). */
        private String name = "unnamed-condition";

        /**
         * The Prometheus metric name to check.
         * Example: litellm_proxy_failed_requests_metric_total
         */
        private String metric = "";

        /**
         * Comparison operator: >, <, >=, <=, ==, !=
         */
        private String operator = ">";

        /** Threshold value to compare the metric against. */
        private double threshold;

        /**
         * Optional label filters to narrow down which metric series to check.
         * Example: {model: "gpt-4", environment: "prod"}
         * All specified labels must match (AND logic within a single condition's label filter).
         */
        private Map<String, String> labelFilter = new LinkedHashMap<>();

        /** Severity to assign when this condition is met: critical, high, medium, low. */
        private String severity = "high";

        /** Human-readable description of what this condition detects. */
        private String description = "";
    }

    public enum DataSource {
        /** Fetch log entries using LogQL from Loki. */
        LOKI,
        /** Fetch metric snapshots using PromQL from Prometheus. */
        PROMETHEUS,
        /** Fetch distributed traces from Tempo (via direct HTTP API or Grafana proxy). */
        TEMPO,
        /** Fetch log documents from OpenSearch using a Query DSL fragment. */
        OPENSEARCH,
        /** Fetch LLM request/response pairs from PostgreSQL for judgment analysis. */
        LLM_LOG
    }

    public enum FlowType {
        /** Send logs/metrics to the LLM for AI-powered analysis. */
        LLM,
        /** Apply pre-configured regex patterns to log lines (no LLM call). */
        REGEX,
        /** Evaluate AND/OR metric threshold conditions against Prometheus metrics (no LLM call). */
        CONDITION,
        /**
         * Evaluate a user-defined JavaScript script against the filtered Tempo/Loki/Prometheus JSON.
         * The script receives a {@code context} variable with the data and must return a JSON object
         * with {@code status} ("ok" or "anomalies_found"), {@code summary}, and {@code findings}.
         * No LLM call is made – analysis is fully deterministic.
         */
        JS,
        /**
         * Perform judgment analysis on LLM logs from PostgreSQL.
         * Fetches LLM request/response pairs and compares responses between models.
         * Uses verifierModel and judgmentModel configured for this flow.
         */
        JUDGING,
        /**
         * Evaluate LLM logs from PostgreSQL using a user-defined JavaScript script.
         * Fetches rows from the llm log database using a user-configured SQL WHERE clause,
         * then runs the JS script once per row with {@code request} (parsed JSON) and
         * {@code response} (parsed JSON) available as variables.
         * No LLM call is made – analysis is fully deterministic.
         */
        LLM_LOG_JS
    }

    public enum ConditionLogic {
        /** All conditions must be met to raise a HIT. */
        AND,
        /** Any single condition being met raises a HIT. */
        OR
    }

    public enum TempoSpanMode {
        /** Send all fetched spans to the LLM (default). */
        ALL_SPANS,
        /** Send a random sample of {@code tempoRandomSpanCount} spans to the LLM. */
        RANDOM_SPANS
    }
}
