// Generated/modified by AI opencode, used model google/claude-sonnet-4-6
package sk.innovaite.orbit.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import sk.innovaite.orbit.config.MetricsConfig;
import sk.innovaite.orbit.config.MonitoringProperties;
import sk.innovaite.orbit.controller.dto.ErrorResponse;
import sk.innovaite.orbit.monitoring.LogQlSelector;
import sk.innovaite.orbit.monitoring.LokiService;
import sk.innovaite.orbit.monitoring.MonitoringEntry;
import sk.innovaite.orbit.monitoring.OpenSearchException;
import sk.innovaite.orbit.monitoring.OpenSearchService;
import sk.innovaite.orbit.monitoring.PrometheusService;
import sk.innovaite.orbit.monitoring.TempoService;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * REST controller that streams real-time monitoring data from Prometheus, Loki, and Tempo
 * to the frontend via Server-Sent Events (SSE).
 */
@Slf4j
@RestController
@RequestMapping("/api/monitoring")
@RequiredArgsConstructor
@Tag(name = "Monitoring", description = "Real-time SSE streams and label discovery for Prometheus, Loki, and Tempo")
public class MonitoringController {

    private static final String SSE_EVENT_ENTRY = "entry";
    private static final String SSE_EVENT_HEARTBEAT = "heartbeat";
    private static final String SSE_SOURCE_PREFIX   = "sse-";
    private static final String STATUS_KEY_ENABLED  = "enabled";

    private static final java.util.regex.Pattern OPENSEARCH_FIELD_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_@.\\-]+$");
    private static final java.util.regex.Pattern OPENSEARCH_INDEX_PATTERN =
            java.util.regex.Pattern.compile("^[A-Za-z0-9_*,.\\-]+$");

    private final PrometheusService prometheusService;
    private final LokiService lokiService;
    private final TempoService tempoService;
    private final OpenSearchService openSearchService;
    private final MonitoringProperties props;
    private final ObjectMapper objectMapper;

    /** Metrics — injected by Spring after construction (field injection avoids Lombok issue). */
    @Autowired(required = false)
    private MetricsConfig metricsConfig;

    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(3);
    private final ExecutorService emitterExecutor = Executors.newCachedThreadPool();

    // ── Prometheus ────────────────────────────────────────────────────────────

    @GetMapping(value = "/prometheus/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
        summary = "Prometheus metrics SSE stream",
        description = """
            Server-Sent Events stream that polls Prometheus at the configured interval and pushes
            new `MonitoringEntry` objects to the client.

            **Event name:** `entry`
            **Heartbeat event:** `heartbeat` (sent when no new data is available)
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter streamPrometheus() {
        SseEmitter emitter = new SseEmitter(0L); // no timeout – client reconnects
        int intervalSec = props.getPrometheus().getPollIntervalSeconds();

        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() ->
                emitterExecutor.execute(() -> pushEntries(emitter, prometheusService.fetchLatest(), "prometheus")),
                0, intervalSec, TimeUnit.SECONDS);

        emitter.onCompletion(() -> future.cancel(true));
        emitter.onTimeout(() -> future.cancel(true));
        emitter.onError(e -> future.cancel(true));
        return emitter;
    }

    // ── Loki ─────────────────────────────────────────────────────────────────

    @GetMapping(value = "/loki/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
        summary = "Loki log entries SSE stream",
        description = """
            Server-Sent Events stream that polls Loki at the configured interval and pushes
            new log `MonitoringEntry` objects to the client.

            **Event name:** `entry`
            **Heartbeat event:** `heartbeat` (sent when no new data is available)
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter streamLoki() {
        SseEmitter emitter = new SseEmitter(0L);
        int intervalSec = props.getLoki().getPollIntervalSeconds();

        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() ->
                emitterExecutor.execute(() ->
                        pushEntries(emitter, lokiService.fetchLatest(intervalSec * 2), "loki")),
                0, intervalSec, TimeUnit.SECONDS);

        emitter.onCompletion(() -> future.cancel(true));
        emitter.onTimeout(() -> future.cancel(true));
        emitter.onError(e -> future.cancel(true));
        return emitter;
    }

    // ── Tempo ─────────────────────────────────────────────────────────────────

    @GetMapping(value = "/tempo/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
        summary = "Tempo traces SSE stream",
        description = """
            Server-Sent Events stream that polls Tempo (via Grafana datasource) at the configured
            interval and pushes new trace `MonitoringEntry` objects to the client.

            **Event name:** `entry`
            **Heartbeat event:** `heartbeat` (sent when no new data is available)
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter streamTempo() {
        SseEmitter emitter = new SseEmitter(0L);
        int intervalSec = props.getTempo().getPollIntervalSeconds();

        // Cursor-based polling: track the last poll time so each call fetches only
        // spans whose startTime falls in [lastPoll, now]. On the very first poll we
        // look back 4× the interval to pre-populate the home screen.
        AtomicReference<Instant> lastPoll = new AtomicReference<>(
                Instant.now().minusSeconds((long) intervalSec * 4));

        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() ->
                emitterExecutor.execute(() -> {
                    Instant from = lastPoll.get();
                    Instant to   = Instant.now();
                    lastPoll.set(to);
                    pushEntries(emitter, tempoService.fetchRange(from, to, null), "tempo");
                }),
                0, intervalSec, TimeUnit.SECONDS);

        emitter.onCompletion(() -> future.cancel(true));
        emitter.onTimeout(() -> future.cancel(true));
        emitter.onError(e -> future.cancel(true));
        return emitter;
    }

    // ── OpenSearch ───────────────────────────────────────────────────────────

    @GetMapping(value = "/opensearch/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
        summary = "OpenSearch log entries SSE stream",
        description = """
            Server-Sent Events stream that polls OpenSearch at the configured interval and pushes
            new log `MonitoringEntry` objects to the client.

            **Event name:** `entry`
            **Heartbeat event:** `heartbeat` (sent when no new data is available)
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter streamOpenSearch() {
        SseEmitter emitter = new SseEmitter(0L);
        int intervalSec = props.getOpenSearch().getPollIntervalSeconds();

        AtomicReference<Instant> lastPoll = new AtomicReference<>(
                Instant.now().minusSeconds((long) intervalSec * 4));

        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() ->
                emitterExecutor.execute(() -> {
                    Instant from = lastPoll.get();
                    Instant to   = Instant.now();
                    lastPoll.set(to);
                    pushEntries(emitter,
                        openSearchService.fetchRange(
                            props.getOpenSearch().getDefaultIndex(),
                            props.getOpenSearch().getDefaultQuery(),
                            from, to,
                            props.getOpenSearch().getMaxHits()),
                        "opensearch");
                }),
                0, intervalSec, TimeUnit.SECONDS);

        emitter.onCompletion(() -> future.cancel(true));
        emitter.onTimeout(()    -> future.cancel(true));
        emitter.onError(e       -> future.cancel(true));
        return emitter;
    }

    // ── Orbit Agent ───────────────────────────────────────────────────────────

    @GetMapping(value = "/orbit-agent/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
        summary = "Orbit agent log SSE stream",
        description = """
            Streams Loki entries that were pushed by Orbit's own agent flows
            (label `source="orbit-agent"`).

            On the first poll the endpoint looks back **1 hour** so existing agent reports are
            shown immediately. Subsequent polls only look back `2 × pollIntervalSeconds` to avoid duplicates.

            **Event name:** `entry`
            **Heartbeat event:** `heartbeat`
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter streamOrbitAgent() {
        SseEmitter emitter = new SseEmitter(0L);
        int intervalSec = props.getLoki().getOrbitAgentPollIntervalSeconds();

        java.util.concurrent.atomic.AtomicBoolean firstPoll = new java.util.concurrent.atomic.AtomicBoolean(true);

        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() ->
                emitterExecutor.execute(() -> {
                    long lookbackSec = firstPoll.getAndSet(false) ? 3600L : intervalSec * 2L;
                    pushEntries(emitter,
                            lokiService.fetchRange(
                                    "{service=\"orbit-agent\"}",
                                    java.time.Instant.now().minusSeconds(lookbackSec),
                                    java.time.Instant.now(),
                                    100),
                            "orbit-agent");
                }),
                0, intervalSec, TimeUnit.SECONDS);

        emitter.onCompletion(() -> future.cancel(true));
        emitter.onTimeout(() -> future.cancel(true));
        emitter.onError(e -> future.cancel(true));
        return emitter;
    }

    // ── Loki live-stream for a specific service ───────────────────────────────

    @GetMapping(value = "/loki/live-stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
        summary = "Loki live-stream for a specific service",
        description = """
            Streams live Loki log entries for a specific service/label in real time.

            On the first poll the endpoint looks back **5 minutes** for immediate context.
            Subsequent polls only look back from the previous poll timestamp to avoid duplicates.

            **Event name:** `entry`
            **Heartbeat event:** `heartbeat`
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter streamLokiForService(
            @Parameter(description = "Loki label key (e.g. service_name, service, app). Must match ^[a-zA-Z_][a-zA-Z0-9_]*$, otherwise 400", required = true)
            @RequestParam String labelKey,
            @Parameter(
                    description = "Loki label value (e.g. nexus-repository). Control characters (C0) are rejected with 400; "
                            + "backslash and double quote are escaped and matched literally",
                    required = true)
            @RequestParam String labelValue,
            @Parameter(description = "Max log lines per poll (1–500, default 100)")
            @RequestParam(defaultValue = "100") int maxLines) {

        int clampedMaxLines = Math.min(Math.max(maxLines, 1), 500);
        int intervalSec = props.getLoki().getLiveStreamPollIntervalSeconds();
        String logQuery = LogQlSelector.build(labelKey, labelValue);

        SseEmitter emitter = new SseEmitter(0L);

        AtomicReference<Instant> lastPollStart = new AtomicReference<>(
                Instant.now().minusSeconds(300));

        ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() ->
                emitterExecutor.execute(() -> {
                    Instant from = lastPollStart.get();
                    Instant to   = Instant.now();
                    lastPollStart.set(to);
                    pushEntries(emitter,
                            lokiService.fetchRange(logQuery, from, to, clampedMaxLines),
                            "loki-live");
                }),
                0, intervalSec, TimeUnit.SECONDS);

        emitter.onCompletion(() -> future.cancel(true));
        emitter.onTimeout(()    -> future.cancel(true));
        emitter.onError(e       -> future.cancel(true));
        return emitter;
    }

    // ── Loki label discovery ──────────────────────────────────────────────────

    @GetMapping("/loki/labels")
    @Operation(
        summary = "List all Loki label names",
        description = "Returns all distinct label names known to Loki. Used by the Loki Queries page.",
        responses = @ApiResponse(responseCode = "200", description = "Array of label name strings")
    )
    public List<String> getLokiLabelNames() {
        return lokiService.fetchLabelNames();
    }

    @GetMapping("/loki/labels/{labelName}/values")
    @Operation(
        summary = "List values for a Loki label",
        description = "Returns all distinct values for a given Loki label name. Used by the Loki Queries page.",
        responses = @ApiResponse(responseCode = "200", description = "Array of label value strings")
    )
    public List<String> getLokiLabelValues(
            @Parameter(description = "Loki label name", required = true)
            @PathVariable String labelName) {
        return lokiService.fetchLabelValues(labelName);
    }

    // ── Prometheus label / metric discovery ───────────────────────────────────

    @GetMapping("/prometheus/labels")
    @Operation(
        summary = "List all Prometheus label names",
        description = "Returns all distinct label names known to Prometheus. Use `__name__` to get all metric names.",
        responses = @ApiResponse(responseCode = "200", description = "Array of label name strings")
    )
    public List<String> getPrometheusLabelNames() {
        return prometheusService.fetchLabelNames();
    }

    @GetMapping("/prometheus/labels/{labelName}/values")
    @Operation(
        summary = "List values for a Prometheus label",
        description = "Returns all distinct values for a given Prometheus label name. Use `__name__` to get all metric names.",
        responses = @ApiResponse(responseCode = "200", description = "Array of label value strings")
    )
    public List<String> getPrometheusLabelValues(
            @Parameter(description = "Prometheus label name (use __name__ for metric names)", required = true)
            @PathVariable String labelName) {
        return prometheusService.fetchLabelValues(labelName);
    }

    // ── Tempo tag / label discovery ───────────────────────────────────────────

    @GetMapping("/tempo/tags")
    @Operation(
        summary = "List all Tempo tag names",
        description = "Returns all distinct tag (attribute) names known to Tempo. Used by the Tempo Queries page.",
        responses = @ApiResponse(responseCode = "200", description = "Array of tag name strings")
    )
    public List<String> getTempoTagNames() {
        return tempoService.fetchTagNames();
    }

    @GetMapping("/tempo/tags/{tagName}/values")
    @Operation(
        summary = "List values for a Tempo tag",
        description = "Returns all distinct values for a given Tempo tag name. Used by the Tempo Queries page.",
        responses = @ApiResponse(responseCode = "200", description = "Array of tag value strings")
    )
    public List<String> getTempoTagValues(
            @Parameter(description = "Tempo tag name (e.g. service.name, http.method)", required = true)
            @PathVariable String tagName) {
        return tempoService.fetchTagValues(tagName);
    }

    // ── OpenSearch index discovery ───────────────────────────────────────────

    @GetMapping("/opensearch/indices")
    @Operation(
        summary = "List all OpenSearch indices",
        description = "Returns all available index names in OpenSearch. Used for query page.",
        responses = @ApiResponse(responseCode = "200", description = "Array of index name strings")
    )
    public List<String> getOpenSearchIndices() {
        return openSearchService.fetchIndexNames();
    }

    /**
     * Maps OpenSearch failures to a JSON {@code {error, message}} body with a meaningful status
     * (400 invalid query, 502/504 upstream failure, 503 disabled) so the UI can show the reason
     * instead of "no data". Messages never contain the OpenSearch URL or credentials.
     */
    @ExceptionHandler(OpenSearchException.class)
    public ResponseEntity<ErrorResponse> handleOpenSearchFailure(OpenSearchException e) {
        log.warn("OpenSearch request failed ({}): {}", e.getStatus().value(), e.getMessage());
        return ResponseEntity.status(e.getStatus()).body(ErrorResponse.of(e.getMessage()));
    }

    @GetMapping("/opensearch/fields")
    @Operation(
        summary = "List fields of an OpenSearch index pattern",
        description = "Returns sorted, flattened (dotted) field names derived from the index mapping. "
                + "Multi-field '.keyword' subfields are skipped. Blank index uses monitoring.opensearch.default-index.",
        responses = {
            @ApiResponse(responseCode = "200", description = "Array of field name strings"),
            @ApiResponse(responseCode = "400", description = "Invalid index pattern", content = @Content)
        }
    )
    public ResponseEntity<List<String>> getOpenSearchFields(
            @Parameter(description = "Index pattern (e.g. logs-*-infra); defaults to the configured default index")
            @RequestParam(required = false) String index) {
        String idx = resolveOpenSearchIndex(index);
        if (!isValidOpenSearchIndex(idx)) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(openSearchService.fetchFieldNames(idx));
    }

    @GetMapping("/opensearch/fields/{fieldName}/values")
    @Operation(
        summary = "List top values of an OpenSearch field",
        description = "Returns up to 50 most frequent values of the field using a terms aggregation "
                + "(falls back to the '.keyword' sub-field for text fields).",
        responses = {
            @ApiResponse(responseCode = "200", description = "Array of value strings"),
            @ApiResponse(responseCode = "400", description = "Invalid field name or index pattern", content = @Content)
        }
    )
    public ResponseEntity<List<String>> getOpenSearchFieldValues(
            @Parameter(description = "Field name (e.g. pan.pan_severity, data_stream.dataset)", required = true)
            @PathVariable String fieldName,
            @Parameter(description = "Index pattern (e.g. logs-*-infra); defaults to the configured default index")
            @RequestParam(required = false) String index) {
        String idx = resolveOpenSearchIndex(index);
        if (!isValidOpenSearchField(fieldName) || !isValidOpenSearchIndex(idx)) {
            return ResponseEntity.badRequest().build();
        }
        return ResponseEntity.ok(openSearchService.fetchFieldValues(idx, fieldName));
    }

    private String resolveOpenSearchIndex(String index) {
        return index == null || index.isBlank() ? props.getOpenSearch().getDefaultIndex() : index.trim();
    }

    static boolean isValidOpenSearchField(String field) {
        return field != null && OPENSEARCH_FIELD_PATTERN.matcher(field).matches();
    }

    static boolean isValidOpenSearchIndex(String index) {
        return index != null && OPENSEARCH_INDEX_PATTERN.matcher(index).matches();
    }

    // ── Loki logs for LLM analysis ────────────────────────────────────────────

    @GetMapping("/loki/logs-for-app")
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponse(responseCode = "401", description = "Missing, invalid or expired credentials", content = @Content)
    @ApiResponse(responseCode = "403", description = "Authenticated, but no ORBIT role or view:read scope", content = @Content)
    @Operation(
        summary = "Fetch Loki logs for a specific app (for LLM analysis)",
        description = """
            Fetches recent Loki log lines for a specific app/service identified by a label key+value.
            Used by the **LLM Analyze** button on Environment Pulse cards.

            Parameters are clamped: `minutes` → [1, 1440], `maxLines` → [1, 500].
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "Log lines and query metadata"
        )
    )
    public ResponseEntity<Map<String, Object>> getLogsForApp(
            @Parameter(description = "Loki label key (e.g. service_name, service, app). Must match ^[a-zA-Z_][a-zA-Z0-9_]*$, otherwise 400", required = true)
            @RequestParam String labelKey,
            @Parameter(description = "Loki label value (e.g. prometheus). Control characters (C0) are rejected with 400; backslash and double quote are escaped and matched literally", required = true)
            @RequestParam String labelValue,
            @Parameter(description = "How many minutes back to look (1–1440, default 60)")
            @RequestParam(defaultValue = "60") int minutes,
            @Parameter(description = "Max log lines to return (1–500, default 200)")
            @RequestParam(defaultValue = "200") int maxLines) {

        int clampedMinutes = Math.min(Math.max(minutes, 1), 1440);
        int clampedMaxLines = Math.min(Math.max(maxLines, 1), 500);

        String logQuery = LogQlSelector.build(labelKey, labelValue);
        Instant now = Instant.now();
        Instant from = now.minusSeconds((long) clampedMinutes * 60);

        List<MonitoringEntry> entries = lokiService.fetchRange(logQuery, from, now, clampedMaxLines);

        entries.sort((a, b) -> Long.compare(b.getEpochMillis(), a.getEpochMillis()));
        List<String> logLines = entries.stream()
                .map(MonitoringEntry::getMessage)
                .collect(Collectors.toList());

        return ResponseEntity.ok(Map.of(
                "query", logQuery,
                "labelKey", labelKey,
                "labelValue", labelValue,
                "minutes", clampedMinutes,
                "logLineCount", logLines.size(),
                "logLines", logLines
        ));
    }

    // ── Status endpoint ───────────────────────────────────────────────────────

    @GetMapping("/status")
    @Operation(
        summary = "Monitoring sources status",
        description = "Returns the enabled state and configured URL for each monitoring source (Prometheus, Loki, Tempo).",
        responses = @ApiResponse(responseCode = "200", description = "Monitoring source status map")
    )
    public java.util.Map<String, Object> status() {
        return java.util.Map.of(
                "prometheus", java.util.Map.of(
                        STATUS_KEY_ENABLED, props.getPrometheus().isEnabled(),
                        "url", props.getPrometheus().getBaseUrl()),
                "loki", java.util.Map.of(
                        STATUS_KEY_ENABLED, props.getLoki().isEnabled(),
                        "url", props.getLoki().getBaseUrl()),
                "tempo", java.util.Map.of(
                        STATUS_KEY_ENABLED, props.getTempo().isEnabled(),
                        "grafanaUrl", props.getTempo().getGrafanaUrl()),
                "opensearch", java.util.Map.of(
                        STATUS_KEY_ENABLED, props.getOpenSearch().isEnabled(),
                        "url", props.getOpenSearch().getBaseUrl()),
                "pollIntervalSeconds", props.getPollIntervalSeconds()
        );
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private void pushEntries(SseEmitter emitter, List<MonitoringEntry> entries, String source) {
        long startTime = System.currentTimeMillis();
        recordSsePoll(source, startTime);

        if (entries.isEmpty()) {
            try {
                emitter.send(SseEmitter.event()
                        .name(SSE_EVENT_HEARTBEAT)
                        .data("{\"source\":\"" + source + "\",\"count\":0}"));
            } catch (IOException e) {
                log.debug("SSE heartbeat failed for {}: {}", source, e.getMessage());
            }
            return;
        }

        entries.sort((a, b) -> Long.compare(b.getEpochMillis(), a.getEpochMillis()));

        for (MonitoringEntry entry : entries) {
            try {
                String json = objectMapper.writeValueAsString(entry);
                emitter.send(SseEmitter.event()
                        .name(SSE_EVENT_ENTRY)
                        .data(json));
            } catch (IOException e) {
                // Golden Signal: Errors — SSE send failure (client disconnected)
                recordMonitoringError("sse_disconnect");
                log.debug("SSE send failed for {}: {}", source, e.getMessage());
                return; // client disconnected
            } catch (Exception e) {
                recordMonitoringError("serialization_error");
                log.warn("Failed to serialize monitoring entry: {}", e.getMessage());
            }
        }
    }

    /**
     * Record an SSE poll cycle for the monitoring source.
     * Measures polling activity, not HTTP request counts (which are covered by
     * http_server_requests_seconds from Spring Boot Actuator).
     */
    private void recordSsePoll(String source, long startTime) {
        if (metricsConfig == null) return;
        try {
            metricsConfig.ssePollsCounter(source).increment();
            long durationMillis = System.currentTimeMillis() - startTime;
            metricsConfig.ssePollTimer(source).record(durationMillis, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            log.debug("Failed to record SSE poll metric: {}", e.getMessage());
        }
    }

    /**
     * Record a monitoring error for Golden Signal: Errors.
     * TELEMETRY_STANDARDS.md: {@code errors_total{project, service, environment, type}}.
     */
    private void recordMonitoringError(String errorType) {
        if (metricsConfig == null) return;
        try {
            metricsConfig.errorsCounter(errorType).increment();
            metricsConfig.requestsFailedCounter(errorType).increment();
        } catch (Exception e) {
            log.debug("Failed to record error metric: {}", e.getMessage());
        }
    }
}
