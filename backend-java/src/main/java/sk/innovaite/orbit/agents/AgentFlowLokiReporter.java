package sk.innovaite.orbit.agents;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import sk.innovaite.orbit.config.MonitoringProperties;
import sk.innovaite.orbit.monitoring.MonitoringHttpClientFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reports agent flow findings back to Loki as structured log entries.
 *
 * <p>Implements the Grafana-recommended three-tier indexing model for Loki ≥ 3.0:
 *
 * <ul>
 *   <li><b>Tier 1 – Stream labels</b> (low cardinality, identifies the stream):
 *       {@code project}, {@code service_namespace}, {@code service_name},
 *       {@code deployment_environment_name}, {@code flow}, {@code level}</li>
 *   <li><b>Tier 2 – Structured metadata</b> (variable values, cheap to filter, no stream explosion):
 *       {@code traceId}, {@code spanId}, {@code status}, {@code findings_count},
 *       {@code max_finding_severity}, {@code window_from}, {@code window_to},
 *       {@code log_lines_analyzed}, {@code service_instance_id}, {@code version}, {@code source}</li>
 *   <li><b>Tier 3 – Log line body</b> (full JSON, parsed on query):
 *       {@code timestamp}, {@code level}, {@code logger}, {@code message},
 *       {@code traceId}, {@code spanId}, {@code service_name}, {@code service_namespace},
 *       {@code project}, {@code deployment_environment_name}, {@code service_instance_id},
 *       {@code version}, {@code context{}}</li>
 * </ul>
 *
 * <p>This allows the findings to be queried in Grafana/Loki and to propagate
 * into the observability environment alongside regular application logs.
 *
 * <p>For PROMETHEUS-sourced flows, the log body includes a {@code metric_snapshot}
 * field in the context with the formatted metric values that triggered the HIT.
 */
@Slf4j
@Service
public class AgentFlowLokiReporter {

    private static final String SERVICE_NAME = "orbit-agent";
    private static final String SERVICE_NAMESPACE = "orbit";
    private static final String LOGGER_NAME  = "orbit.flows";

    // ── Severity levels ─────────────────────────────────────────────────────────
    private static final String SEVERITY_CRITICAL = "critical";
    private static final String SEVERITY_HIGH    = "high";
    private static final String SEVERITY_MEDIUM  = "medium";
    private static final String SEVERITY_LOW     = "low";
    private static final String SEVERITY_NONE    = "none";

    // ── Log levels ─────────────────────────────────────────────────────────────
    private static final String LOG_LEVEL_WARN  = "warn";
    private static final String LOG_LEVEL_ERROR = "error";
    private static final String LOG_LEVEL_INFO  = "info";

    // ── Data source defaults ──────────────────────────────────────────────────
    private static final String SOURCE_LLM   = "LLM";
    private static final String SOURCE_TEMPO = "TEMPO";
    private static final String SOURCE_LOKI  = "LOKI";

    // ── HTTP/API ───────────────────────────────────────────────────────────────
    private static final String CONTENT_TYPE_JSON = "application/json";

    // ── Execution status ───────────────────────────────────────────────────────
    private static final String STATUS_ANOMALIES_FOUND = "anomalies_found";

    // ── JSON field names (used in Loki payload construction) ──────────────────
    private static final String FIELD_TRACE_ID = "traceId";
    private static final String FIELD_SPAN_ID = "spanId";
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_LEVEL = "level";
    private static final String FIELD_SERVICE_NAME = "service_name";
    private static final String FIELD_SERVICE_NAMESPACE = "service_namespace";
    private static final String FIELD_PROJECT = "project";
    private static final String FIELD_DEPLOYMENT_ENV = "deployment_environment_name";
    private static final String FIELD_SERVICE_INSTANCE_ID = "service_instance_id";
    private static final String FIELD_VERSION = "version";
    private static final String FIELD_MESSAGE = "message";
    private static final String FIELD_LOGGER = "logger";
    private static final String FIELD_TIMESTAMP = "timestamp";
    private static final String FIELD_CONTEXT = "context";
    private static final String FIELD_FLOW = "flow";
    private static final String FIELD_FLOW_TYPE = "flow_type";
    private static final String FIELD_SOURCE = "source";
    private static final String FIELD_WINDOW_FROM = "window_from";
    private static final String FIELD_WINDOW_TO = "window_to";
    private static final String FIELD_LOG_LINES_ANALYZED = "log_lines_analyzed";
    private static final String FIELD_FINDINGS = "findings";
    private static final String FIELD_SUMMARY = "summary";
    private static final String FIELD_MAX_FINDING_SEVERITY = "max_finding_severity";
    private static final String FIELD_FINDINGS_COUNT = "findings_count";
    private static final String FIELD_SEVERITY = "severity";
    private static final String FIELD_DESCRIPTION = "description";
    private static final String FIELD_EVIDENCE = "evidence";
    private static final String FIELD_STREAM = "stream";
    private static final String FIELD_VALUES = "values";
    private static final String FIELD_STREAMS = "streams";
    private static final String FIELD_ERROR = "error";
    private static final String FIELD_ERROR_TYPE = "type";
    private static final String FIELD_METRIC_SNAPSHOT = "metric_snapshot";
    private static final String FIELD_SNAPSHOT_TRUNCATED = "snapshot_truncated";

    // ── Size limits ────────────────────────────────────────────────────────────
    /**
     * Hard cap on metric_snapshot field size (UTF-8 bytes) before Loki push.
     * Loki's default max line size is 256 KB; keeping the snapshot well under that
     * ensures the full log line remains valid JSON even if Fix 1 (slim snapshot) is
     * bypassed by a future code path or a very large number of fired conditions.
     */
    private static final int MAX_METRIC_SNAPSHOT_BYTES = 4096;

    private final MonitoringProperties.LokiProps cfg;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final String authHeader;

    /** Service instance ID (<pod-uid>.<pod-name>) — same source as the rest of app telemetry. */
    @Value("${orbit.telemetry.instance-id:local.local}")
    private String serviceInstanceId;

    public AgentFlowLokiReporter(MonitoringProperties props) {
        this.cfg = props.getLoki();
        // Use the same HttpClient factory as LokiService so the configured extra CA certificates
        // (ORBIT_TLS_CA_CERT_PATH) are trusted when pushing to HTTPS Loki endpoints.
        this.httpClient = MonitoringHttpClientFactory.build(cfg.getTimeoutSeconds());
        this.authHeader = buildBasicAuth(cfg.getUsername(), cfg.getPassword());
        log.info("AgentFlowLokiReporter initialized – push target: {}/loki/api/v1/push "
                        + "(enabled={}, auth={}, project={}, service_namespace={}, service_name={}, "
                        + "deployment_environment_name={}, version={})",
                cfg.getBaseUrl(), cfg.isEnabled(), authHeader != null ? "Basic" : "none",
                cfg.getProject(), SERVICE_NAMESPACE, SERVICE_NAME, cfg.getEnvironment(), cfg.getVersion());
        if (cfg.getVersion() == null || cfg.getVersion().isBlank() || "unknown".equalsIgnoreCase(cfg.getVersion())) {
            log.warn("AgentFlowLokiReporter: ORBIT_VERSION is '{}' – set the env var to a real release "
                    + "version so Loki structured metadata version field is useful for release tracking",
                    cfg.getVersion());
        }
    }

    /**
     * Push the findings of a flow execution to Loki.
     * Called only when anomalies are found.
     *
     * @param execution the completed flow execution with findings
     * @return the Loki JSON payload that was sent (or null if disabled/error)
     */
    public String reportFindings(FlowExecution execution) {
        return pushToLoki(execution);
    }

    /**
     * Push a completed flow execution result to Loki only when anomalies are found.
     * OK and other non-anomaly statuses are intentionally skipped to avoid noise.
     *
     * @param execution the completed flow execution
     * @return the Loki JSON payload that was sent (or null if skipped/disabled/error)
     */
    public String reportExecution(FlowExecution execution) {
        if (execution.getStatus() != FlowExecution.ExecutionStatus.ANOMALIES_FOUND) {
            log.debug("Flow '{}': skipping Loki push – status is {} (only ANOMALIES_FOUND is reported)",
                    execution.getFlowName(), execution.getStatus());
            return null;
        }
        return pushToLoki(execution);
    }

    /**
     * Push one Loki entry per span result from a per-span LLM evaluation (TEMPO flows).
     * Only spans with status ANOMALIES_FOUND are pushed.
     *
     * @param execution the completed execution (must have spanResults populated)
     * @return combined payload strings joined by newline (for UI display), or null if nothing pushed
     */
    public String reportExecutionPerSpan(FlowExecution execution) {
        if (!cfg.isEnabled() || cfg.getBaseUrl().isBlank()) {
            log.debug("Loki reporter disabled or not configured – skipping per-span report");
            return null;
        }
        if (execution.getSpanResults() == null || execution.getSpanResults().isEmpty()) {
            log.debug("Flow '{}': no spanResults to report per-span", execution.getFlowName());
            return null;
        }

        List<String> payloads = new ArrayList<>();
        for (FlowExecution.SpanResult sr : execution.getSpanResults()) {
            if (!STATUS_ANOMALIES_FOUND.equalsIgnoreCase(sr.getStatus())) {
                log.debug("Flow '{}': skipping span {} – status is {} (only anomalies_found pushed)",
                        execution.getFlowName(), sr.getSpanId(), sr.getStatus());
                continue;
            }
            String payload = pushSpanToLoki(execution, sr);
            if (payload != null) payloads.add(payload);
        }

        return payloads.isEmpty() ? null : String.join("\n", payloads);
    }

    /**
     * Push a single Loki entry for one span result.
     */
    private String pushSpanToLoki(FlowExecution execution, FlowExecution.SpanResult sr) {
        try {
            String logLevel      = deriveSpanLogLevel(execution);
            String maxSeverity   = deriveSpanMaxFindingSeverity(sr);

            String logLine            = buildSpanLogLineBody(execution, sr, logLevel, maxSeverity);
            Map<String, String> md    = buildSpanStructuredMetadata(execution, sr, maxSeverity);
            Map<String, String> labels = buildSpanStreamLabels(execution, logLevel);
            String payloadJson        = buildSpanLokiPayload(logLine, md, labels);

            return sendSpanToLoki(payloadJson, execution, sr);

        } catch (Exception e) {
            log.warn("Flow '{}': failed to push span {} to Loki: {}",
                    execution.getFlowName(), sr.getSpanId(), e.getMessage());
            return null;
        }
    }

    private String deriveSpanLogLevel(FlowExecution execution) {
        return execution.getLokiSeverity() != null && !execution.getLokiSeverity().isBlank()
                ? execution.getLokiSeverity().toLowerCase() : LOG_LEVEL_WARN;
    }

    private String deriveSpanMaxFindingSeverity(FlowExecution.SpanResult sr) {
        if (sr.getFindings() == null || sr.getFindings().isEmpty()) {
            return SEVERITY_NONE;
        }
        String maxFindingSeverity = SEVERITY_NONE;
        for (FlowExecution.Finding f : sr.getFindings()) {
            String s = f.getSeverity() != null ? f.getSeverity().toLowerCase() : SEVERITY_LOW;
            if (SEVERITY_CRITICAL.equals(s)) { maxFindingSeverity = SEVERITY_CRITICAL; break; }
            if (SEVERITY_HIGH.equals(s))     { maxFindingSeverity = SEVERITY_HIGH; }
            else if (SEVERITY_MEDIUM.equals(s) && !SEVERITY_HIGH.equals(maxFindingSeverity)) { maxFindingSeverity = SEVERITY_MEDIUM; }
            else if (SEVERITY_LOW.equals(s)  && SEVERITY_NONE.equals(maxFindingSeverity))    { maxFindingSeverity = SEVERITY_LOW; }
        }
        return maxFindingSeverity;
    }

    private String buildSpanLogLineBody(
            FlowExecution execution,
            FlowExecution.SpanResult sr,
            String logLevel,
            String maxSeverity) throws Exception {

        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put(FIELD_TIMESTAMP, Instant.now().toString());
        body.put(FIELD_LEVEL, logLevel);
        body.put(FIELD_LOGGER, LOGGER_NAME + "." + sanitizeFlowName(execution.getFlowName()));
        String customMsg = execution.getLokiMessage();
        body.put(FIELD_MESSAGE, (customMsg != null && !customMsg.isBlank())
                ? customMsg
                : "Anomalies found in TEMPO analysis for flow '" + execution.getFlowName() + "'");
        body.put(FIELD_TRACE_ID, sr.getTraceId() != null ? sr.getTraceId() : "");
        body.put(FIELD_SPAN_ID,  sr.getSpanId()  != null ? sr.getSpanId()  : "");
        body.put(FIELD_SERVICE_NAME, SERVICE_NAME);
        body.put(FIELD_SERVICE_NAMESPACE, SERVICE_NAMESPACE);
        body.put(FIELD_PROJECT, cfg.getProject());
        body.put(FIELD_DEPLOYMENT_ENV, cfg.getEnvironment());
        body.put(FIELD_SERVICE_INSTANCE_ID, serviceInstanceId);
        body.put(FIELD_VERSION, cfg.getVersion());

        Map<String, Object> context = new java.util.LinkedHashMap<>();
        context.put(FIELD_FLOW, execution.getFlowName());
        context.put(FIELD_FLOW_TYPE, execution.getFlowType() != null ? execution.getFlowType() : SOURCE_LLM);
        context.put(FIELD_SOURCE, execution.getSource() != null ? execution.getSource() : SOURCE_TEMPO);
        context.put(FIELD_STATUS, sr.getStatus());
        context.put(FIELD_WINDOW_FROM, execution.getWindowFrom());
        context.put(FIELD_WINDOW_TO, execution.getWindowTo());
        context.put(FIELD_LOG_LINES_ANALYZED, execution.getLogLineCount());
        String cleanSummary = sanitizeSummary(sr.getSummary());
        if (cleanSummary != null) {
            context.put(FIELD_SUMMARY, cleanSummary);
        }
        if (sr.getFindings() != null && !sr.getFindings().isEmpty()) {
            context.put(FIELD_MAX_FINDING_SEVERITY, maxSeverity);
            List<Map<String, String>> fList = new java.util.ArrayList<>();
            for (FlowExecution.Finding f : sr.getFindings()) {
                Map<String, String> fm = new java.util.LinkedHashMap<>();
                fm.put(FIELD_SEVERITY, f.getSeverity());
                fm.put(FIELD_DESCRIPTION, f.getDescription());
                if (f.getEvidence() != null) fm.put(FIELD_EVIDENCE, f.getEvidence());
                fList.add(fm);
            }
            context.put(FIELD_FINDINGS, fList);
        }
        body.put(FIELD_CONTEXT, context);

        return objectMapper.writeValueAsString(body);
    }

    private Map<String, String> buildSpanStructuredMetadata(
            FlowExecution execution,
            FlowExecution.SpanResult sr,
            String maxSeverity) {

        Map<String, String> md = new java.util.LinkedHashMap<>();
        // Omit traceId/spanId from metadata when blank — avoids indexing empty strings in Loki
        if (sr.getTraceId() != null && !sr.getTraceId().isBlank()) md.put(FIELD_TRACE_ID, sr.getTraceId());
        if (sr.getSpanId()  != null && !sr.getSpanId().isBlank())  md.put(FIELD_SPAN_ID,  sr.getSpanId());
        md.put(FIELD_STATUS, sr.getStatus());
        md.put(FIELD_FINDINGS_COUNT, String.valueOf(sr.getFindings() != null ? sr.getFindings().size() : 0));
        if (!SEVERITY_NONE.equals(maxSeverity)) md.put(FIELD_MAX_FINDING_SEVERITY, maxSeverity);
        // source lives in body context{} only; flow_type is kept here as a cheap filter dimension
        if (execution.getFlowType() != null) md.put(FIELD_FLOW_TYPE, execution.getFlowType());
        if (execution.getWindowFrom() != null) md.put(FIELD_WINDOW_FROM, execution.getWindowFrom());
        if (execution.getWindowTo()   != null) md.put(FIELD_WINDOW_TO,   execution.getWindowTo());
        md.put(FIELD_VERSION, cfg.getVersion());
        md.put(FIELD_SERVICE_INSTANCE_ID, serviceInstanceId);

        return md;
    }

    private Map<String, String> buildSpanStreamLabels(FlowExecution execution, String logLevel) {
        Map<String, String> streamLabels = new java.util.LinkedHashMap<>();
        streamLabels.put(FIELD_PROJECT,      cfg.getProject());
        streamLabels.put(FIELD_SERVICE_NAMESPACE, SERVICE_NAMESPACE);
        streamLabels.put(FIELD_SERVICE_NAME, SERVICE_NAME);
        streamLabels.put(FIELD_DEPLOYMENT_ENV, cfg.getEnvironment());
        streamLabels.put(FIELD_FLOW,         execution.getFlowName());
        streamLabels.put(FIELD_LEVEL,        logLevel);
        // source is NOT a stream label — it lives in context{} in the body (Tier 3).
        return streamLabels;
    }

    private String buildSpanLokiPayload(
            String logLine,
            Map<String, String> structuredMetadata,
            Map<String, String> streamLabels) throws Exception {

        Instant now = Instant.now();
        long nowNs = now.getEpochSecond() * 1_000_000_000L + now.getNano();
        List<Object> valueEntry = List.of(String.valueOf(nowNs), logLine, structuredMetadata);

        Map<String, Object> stream = new java.util.LinkedHashMap<>();
        stream.put(FIELD_STREAM, streamLabels);
        stream.put(FIELD_VALUES, List.of(valueEntry));

        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put(FIELD_STREAMS, List.of(stream));

        return objectMapper.writeValueAsString(payload);
    }

    private String sendSpanToLoki(
            String payloadJson,
            FlowExecution execution,
            FlowExecution.SpanResult sr) {

        String url = cfg.getBaseUrl() + cfg.getPushPath();

        HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                .header("Content-Type", CONTENT_TYPE_JSON)
                .POST(HttpRequest.BodyPublishers.ofString(payloadJson, StandardCharsets.UTF_8));
        if (authHeader != null) reqBuilder.header("Authorization", authHeader);

        HttpResponse<String> response;
        try {
            response = httpClient.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
        } catch (Exception e) {
            log.warn("Flow '{}': failed to push span {} to Loki: {}",
                    execution.getFlowName(), sr.getSpanId(), e.getMessage());
            if (e instanceof InterruptedException || e.getCause() instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }

        if (response.statusCode() == 204 || response.statusCode() == 200) {
            log.info("Flow '{}': span {} reported to Loki OK (http={})",
                    execution.getFlowName(), sr.getSpanId(), response.statusCode());
        } else {
            log.warn("Flow '{}': Loki per-span push returned HTTP {} for span {}",
                    execution.getFlowName(), response.statusCode(), sr.getSpanId());
        }
        return payloadJson;
    }

    // ── Internal push ─────────────────────────────────────────────────────────

    /**
     * Build the Loki payload and push it. Returns the payload JSON string so callers
     * can store it in the {@link FlowExecution} for display in the UI.
     */
    private String pushToLoki(FlowExecution execution) {
        if (!cfg.isEnabled() || cfg.getBaseUrl().isBlank()) {
            log.debug("Loki reporter disabled or not configured – skipping execution report");
            return null;
        }

        try {
            // Derive the log level from the execution status (not from finding severity)
            String logLevel = deriveLogLevel(execution);

            // Derive the highest finding severity for structured metadata
            String maxFindingSeverity = deriveMaxFindingSeverity(execution);

            // Count findings
            int findingsCount = execution.getFindings() != null ? execution.getFindings().size() : 0;

            // Build the three tiers
            String logLine = buildLogLine(execution, logLevel, maxFindingSeverity);
            Map<String, String> structuredMetadata = buildStructuredMetadata(
                    execution, maxFindingSeverity, findingsCount);
            String payload = buildLokiPayload(execution, logLevel, logLine, structuredMetadata);

            String url = cfg.getBaseUrl() + cfg.getPushPath();

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header("Content-Type", CONTENT_TYPE_JSON)
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));

            if (authHeader != null) {
                reqBuilder.header("Authorization", authHeader);
            }

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 204 || response.statusCode() == 200) {
                log.info("Flow '{}': execution reported to Loki OK (status={}, http={}, url={})",
                        execution.getFlowName(), execution.getStatus(), response.statusCode(), url);
            } else {
                log.warn("Flow '{}': Loki push returned HTTP {} – body='{}' url='{}'",
                        execution.getFlowName(), response.statusCode(), response.body(), url);
            }

            return payload;

        } catch (Exception e) {
            log.warn("Flow '{}': failed to report execution to Loki (url='{}'): {} – {}",
                    execution.getFlowName(),
                    cfg.getBaseUrl() + cfg.getPushPath(),
                    e.getClass().getSimpleName(),
                    e.getMessage());
            if (e instanceof InterruptedException || e.getCause() instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return null;
        }
    }

    // ── Tier 3: Log line body ─────────────────────────────────────────────────

    /**
     * Build the JSON log line body aligned to TELEMETRY_STANDARDS.md schema.
     * Orbit-specific fields (findings, summary, window_*) are nested inside {@code context{}}.
     * Fields that are stream labels or structured metadata are NOT duplicated here.
     *
     * <p>For PROMETHEUS-sourced flows, the context includes a {@code metric_snapshot} field
     * with the formatted metric values that triggered the HIT, and a {@code source} field.
     */
    private String buildLogLine(FlowExecution execution, String logLevel, String maxFindingSeverity) {
        try {
            String status = execution.getStatus().name().toLowerCase();
            boolean hasAnomalies = execution.getFindings() != null && !execution.getFindings().isEmpty();

            Map<String, Object> body = new LinkedHashMap<>();

            // ── Standard telemetry fields ──────────────────────────────────────
            body.put(FIELD_TIMESTAMP, Instant.now().toString());
            body.put(FIELD_LEVEL, logLevel);
            body.put(FIELD_LOGGER, LOGGER_NAME + "." + sanitizeFlowName(execution.getFlowName()));
            body.put(FIELD_MESSAGE, buildMessage(execution));

            // Correlation IDs: for TEMPO-sourced flows, use the analyzed trace/span IDs
            String traceId = (execution.getTempoTraceIds() != null && !execution.getTempoTraceIds().isBlank())
                    ? execution.getTempoTraceIds()
                    : "";
            String spanId = (execution.getTempoSpanIds() != null && !execution.getTempoSpanIds().isBlank())
                    ? execution.getTempoSpanIds()
                    : "";
            body.put(FIELD_TRACE_ID, traceId);
            body.put(FIELD_SPAN_ID, spanId);

            // Identity fields (canonical values — not duplicated from stream labels,
            // but kept in body so the log line is self-contained for full-text search)
            body.put(FIELD_SERVICE_NAME, SERVICE_NAME);
            body.put(FIELD_SERVICE_NAMESPACE, SERVICE_NAMESPACE);
            body.put(FIELD_PROJECT, cfg.getProject());
            body.put(FIELD_DEPLOYMENT_ENV, cfg.getEnvironment());
            body.put(FIELD_SERVICE_INSTANCE_ID, serviceInstanceId);
            body.put(FIELD_VERSION, cfg.getVersion());

            // ── Orbit-specific context ─────────────────────────────────────────
            body.put(FIELD_CONTEXT, buildLogLineContext(execution, status, hasAnomalies, maxFindingSeverity));

            if (execution.getErrorMessage() != null) {
                Map<String, String> error = new LinkedHashMap<>();
                error.put(FIELD_ERROR_TYPE, execution.getErrorType() != null ? execution.getErrorType() : "unknown");
                error.put(FIELD_MESSAGE, execution.getErrorMessage());
                body.put(FIELD_ERROR, error);
            }

            return objectMapper.writeValueAsString(body);
        } catch (Exception e) {
            // Minimal safe fallback
            return "{\"" + FIELD_LEVEL + "\":\"error\",\""
                    + FIELD_LOGGER + "\":\"" + LOGGER_NAME + "\","
                    + "\"" + FIELD_MESSAGE + "\":\"Failed to serialize log body\","
                    + "\"" + FIELD_SERVICE_NAME + "\":\"" + SERVICE_NAME + "\"}";
        }
    }

    /**
     * Build the Orbit-specific context sub-map for the log-line body.
     * Includes flow metadata, analysis window, summary, metric snapshot, and findings.
     */
    private Map<String, Object> buildLogLineContext(
            FlowExecution execution,
            String status,
            boolean hasAnomalies,
            String maxFindingSeverity) {

        Map<String, Object> context = new LinkedHashMap<>();
        context.put(FIELD_FLOW, execution.getFlowName());
        context.put(FIELD_FLOW_TYPE, execution.getFlowType() != null ? execution.getFlowType() : SOURCE_LLM);
        context.put(FIELD_SOURCE, execution.getSource() != null ? execution.getSource() : SOURCE_LOKI);
        context.put(FIELD_STATUS, status);
        context.put(FIELD_WINDOW_FROM, execution.getWindowFrom());
        context.put(FIELD_WINDOW_TO, execution.getWindowTo());
        context.put(FIELD_LOG_LINES_ANALYZED, execution.getLogLineCount());

        String cleanSummary = sanitizeSummary(execution.getSummary());
        if (cleanSummary != null) {
            context.put(FIELD_SUMMARY, cleanSummary);
        }

        if (execution.getMetricSnapshot() != null && !execution.getMetricSnapshot().isBlank()) {
            context.put(FIELD_METRIC_SNAPSHOT, capMetricSnapshot(execution.getMetricSnapshot(), context));
        }

        if (hasAnomalies) {
            context.put(FIELD_MAX_FINDING_SEVERITY, maxFindingSeverity);
            List<Map<String, String>> findings = new ArrayList<>();
            for (FlowExecution.Finding f : execution.getFindings()) {
                Map<String, String> fm = new LinkedHashMap<>();
                fm.put(FIELD_SEVERITY, f.getSeverity());
                fm.put(FIELD_DESCRIPTION, f.getDescription());
                if (f.getEvidence() != null) fm.put(FIELD_EVIDENCE, f.getEvidence());
                findings.add(fm);
            }
            context.put(FIELD_FINDINGS, findings);
        }

        return context;
    }

    // ── Tier 2: Structured metadata ───────────────────────────────────────────

    /**
     * Build the Loki structured-metadata map (third element of each values[] entry).
     * These are variable values that are cheap to filter on without exploding stream cardinality.
     */
    private Map<String, String> buildStructuredMetadata(
            FlowExecution execution, String maxFindingSeverity, int findingsCount) {

        Map<String, String> md = new LinkedHashMap<>();

        // Correlation IDs — only populated for TEMPO-sourced flows; omitted when blank
        // to avoid Loki indexing empty-string metadata entries for every non-TEMPO entry.
        String mdTraceId = (execution.getTempoTraceIds() != null && !execution.getTempoTraceIds().isBlank())
                ? execution.getTempoTraceIds() : null;
        String mdSpanId  = (execution.getTempoSpanIds()  != null && !execution.getTempoSpanIds().isBlank())
                ? execution.getTempoSpanIds()  : null;
        if (mdTraceId != null) md.put(FIELD_TRACE_ID, mdTraceId);
        if (mdSpanId  != null) md.put(FIELD_SPAN_ID,  mdSpanId);

        // Result attributes
        md.put(FIELD_STATUS, execution.getStatus().name().toLowerCase());
        md.put(FIELD_FINDINGS_COUNT, String.valueOf(findingsCount));
        if (findingsCount > 0) {
            md.put(FIELD_MAX_FINDING_SEVERITY, maxFindingSeverity);
        }

        // flow_type is a useful cheap filter dimension; source lives in body context{} only
        if (execution.getFlowType() != null) md.put(FIELD_FLOW_TYPE, execution.getFlowType());

        // Analysis window
        if (execution.getWindowFrom() != null) md.put(FIELD_WINDOW_FROM, execution.getWindowFrom());
        if (execution.getWindowTo()   != null) md.put(FIELD_WINDOW_TO,   execution.getWindowTo());
        md.put(FIELD_LOG_LINES_ANALYZED, String.valueOf(execution.getLogLineCount()));

        // Release tracking
        md.put(FIELD_VERSION, cfg.getVersion());
        md.put(FIELD_SERVICE_INSTANCE_ID, serviceInstanceId);

        return md;
    }

    // ── Tier 1: Stream labels + payload assembly ──────────────────────────────

    /**
     * Build the full Loki push payload with correct three-tier structure.
     *
     * <pre>
     * {
     *   "streams": [{
     *     "stream": { project, service_namespace, service_name, deployment_environment_name, flow, level },
     *     "values": [[ "<nanoseconds>", "<log line>", { structured-metadata } ]]
     *   }]
     * }
     * </pre>
     */
    private String buildLokiPayload(
            FlowExecution execution,
            String logLevel,
            String logLine,
            Map<String, String> structuredMetadata) throws Exception {

        // Tier 1 — stream labels (low cardinality, identifies the stream)
        Map<String, String> streamLabels = new LinkedHashMap<>();
        streamLabels.put(FIELD_PROJECT,      cfg.getProject());
        streamLabels.put(FIELD_SERVICE_NAMESPACE, SERVICE_NAMESPACE);
        streamLabels.put(FIELD_SERVICE_NAME, SERVICE_NAME);
        streamLabels.put(FIELD_DEPLOYMENT_ENV, cfg.getEnvironment());
        streamLabels.put(FIELD_FLOW,         execution.getFlowName());
        streamLabels.put(FIELD_LEVEL,        logLevel);       // actual log level, not finding severity
        // Mark test flows with a dedicated label so monitoring dashboards and LogQL queries
        // can trivially exclude test-flow noise without fragile name-based heuristics:
        //   {service_name="orbit-agent"} | flow_test != "true"
        if (execution.isTest()) {
            streamLabels.put("flow_test", "true");
        }
        // source is NOT a stream label — it lives in context{} in the body (Tier 3).
        // Adding it here would duplicate it across tiers and inflate stream cardinality.

        // Timestamp in nanoseconds
        Instant now = Instant.now();
        long nowNs = now.getEpochSecond() * 1_000_000_000L + now.getNano();

        // values[] entry: [timestamp_ns, log_line, structured_metadata]
        List<Object> valueEntry = List.of(String.valueOf(nowNs), logLine, structuredMetadata);

        Map<String, Object> stream = new LinkedHashMap<>();
        stream.put(FIELD_STREAM, streamLabels);
        stream.put(FIELD_VALUES, List.of(valueEntry));

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put(FIELD_STREAMS, List.of(stream));

        return objectMapper.writeValueAsString(payload);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Derive the log level from the execution status.
     * For ANOMALIES_FOUND, uses the per-flow {@code lokiSeverity} setting (default: "warn").
     * ERROR status always maps to "error". All other statuses map to "info".
     */
    private static String deriveLogLevel(FlowExecution execution) {
        return switch (execution.getStatus()) {
            case ANOMALIES_FOUND -> {
                String sev = execution.getLokiSeverity();
                yield (sev != null && !sev.isBlank()) ? sev.toLowerCase() : LOG_LEVEL_WARN;
            }
            case ERROR           -> LOG_LEVEL_ERROR;
            default              -> LOG_LEVEL_INFO;   // OK, PENDING, NO_LOGS
        };
    }

    /**
     * Derive the highest finding severity across all findings.
     * Returns "none" when there are no findings.
     */
    private static String deriveMaxFindingSeverity(FlowExecution execution) {
        if (execution.getFindings() == null || execution.getFindings().isEmpty()) {
            return SEVERITY_NONE;
        }
        String max = SEVERITY_LOW;
        for (FlowExecution.Finding f : execution.getFindings()) {
            String s = f.getSeverity() != null ? f.getSeverity().toLowerCase() : SEVERITY_LOW;
            if (SEVERITY_CRITICAL.equals(s)) { max = SEVERITY_CRITICAL; break; }
            if (SEVERITY_HIGH.equals(s))     { max = SEVERITY_HIGH; }
            else if (SEVERITY_MEDIUM.equals(s) && !SEVERITY_HIGH.equals(max)) { max = SEVERITY_MEDIUM; }
        }
        return max;
    }

    /**
     * Build a human-readable one-line message for the log body.
     * For ANOMALIES_FOUND, uses the per-flow {@code lokiMessage} when configured;
     * otherwise falls back to the auto-generated default.
     */
    private static String buildMessage(FlowExecution execution) {
        String source = execution.getSource() != null ? execution.getSource() : SOURCE_LOKI;
        return switch (execution.getStatus()) {
            case ANOMALIES_FOUND -> {
                String custom = execution.getLokiMessage();
                yield (custom != null && !custom.isBlank())
                        ? custom
                        : "Anomalies found in " + source + " analysis for flow '"
                                + execution.getFlowName() + "'";
            }
            case OK              -> "Analysis complete – no anomalies for flow '"
                    + execution.getFlowName() + "'";
            case ERROR           -> "Flow '" + execution.getFlowName() + "' execution failed";
            case NO_LOGS         -> "No data found in window for flow '"
                    + execution.getFlowName() + "'";
            default              -> "Flow '" + execution.getFlowName()
                    + "' execution: " + execution.getStatus();
        };
    }

    /** Convert a flow name to a valid logger-name segment (dots, no spaces). */
    private static String sanitizeFlowName(String flowName) {
        if (flowName == null) return "unknown";
        return flowName.toLowerCase().replaceAll("[^a-z0-9_]", "_");
    }

    /**
     * Cap the metric_snapshot field to {@link #MAX_METRIC_SNAPSHOT_BYTES} UTF-8 bytes.
     * If truncation occurs, appends a trailing marker and sets {@code snapshot_truncated=true}
     * in the context map so LogQL queries can detect and filter truncated lines.
     *
     * <p>This is a safety net independent of Fix 1 (slim snapshot). Even if a future
     * code path or a very large number of fired conditions produces a large snapshot,
     * the Loki 256 KB hard line-size limit will never be hit by this field alone.
     */
    private String capMetricSnapshot(String snapshot, Map<String, Object> context) {
        byte[] bytes = snapshot.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= MAX_METRIC_SNAPSHOT_BYTES) {
            return snapshot;
        }
        String truncated = truncateUtf8(snapshot, MAX_METRIC_SNAPSHOT_BYTES - 32) + "\n... (truncated)";
        context.put(FIELD_SNAPSHOT_TRUNCATED, Boolean.TRUE);
        log.warn("metric_snapshot truncated from {} bytes to {} bytes for Loki push",
                bytes.length, truncated.getBytes(StandardCharsets.UTF_8).length);
        return truncated;
    }

    /**
     * Truncate a String to at most {@code maxBytes} UTF-8 bytes without splitting
     * a multi-byte codepoint. Returns the longest prefix that fits.
     */
    private static String truncateUtf8(String s, int maxBytes) {
        if (maxBytes <= 0) return "";
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) return s;
        // Walk back from maxBytes to find a valid UTF-8 character boundary.
        // UTF-8 continuation bytes have the bit pattern 10xxxxxx (0x80–0xBF).
        int end = maxBytes;
        while (end > 0 && (bytes[end] & 0xC0) == 0x80) {
            end--;
        }
        return new String(bytes, 0, end, StandardCharsets.UTF_8);
    }

    /**
     * Sanitize a summary string before including it in the log body.
     *
     * <p>Returns {@code null} (meaning: skip the field) when the value is:
     * <ul>
     *   <li>null or blank</li>
     *   <li>an LLM scratchpad prefix — starts with "thought" (case-insensitive)</li>
     *   <li>a no-op placeholder — "no summary", "no summary provided", "n/a" (trimmed, case-insensitive)</li>
     * </ul>
     * Otherwise trims to 2000 characters to cap log-line body size.
     */
    private static String sanitizeSummary(String summary) {
        if (summary == null || summary.isBlank()) return null;
        String trimmed = summary.strip();
        String lower   = trimmed.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("thought")) return null;
        if (lower.equals("no summary") || lower.equals("no summary provided") || lower.equals("n/a")) return null;
        return trimmed.length() > 2000 ? trimmed.substring(0, 2000) : trimmed;
    }

    private static String buildBasicAuth(String username, String password) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            return null;
        }
        String credentials = username + ":" + password;
        return "Basic " + Base64.getEncoder().encodeToString(
                credentials.getBytes(StandardCharsets.UTF_8));
    }
}
