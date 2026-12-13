package sk.innovaite.orbit.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import sk.innovaite.orbit.config.MonitoringProperties;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Polls Tempo traces.
 *
 * <p>Supports two access modes (tried in order):
 * <ol>
 *   <li><b>Direct Tempo HTTP API</b> – when {@code monitoring.tempo.base-url} is set.
 *       Uses {@code GET /api/search?start=&end=&limit=} on the Tempo HTTP endpoint.</li>
 *   <li><b>Grafana datasource proxy</b> – when {@code monitoring.tempo.grafana-url} is set.
 *       Uses {@code GET /api/datasources/proxy/uid/{uid}/api/search} through Grafana.</li>
 * </ol>
 *
 * <p>Auth: Bearer token (preferred) or Basic Auth for both modes.
 */
@Slf4j
@Service
public class TempoService {

    // ── HTTP Headers ───────────────────────────────────────────────────────────
    private static final String CONTENT_TYPE_JSON = "application/json";

    // ── Default Values ─────────────────────────────────────────────────────────
    private static final String DEFAULT_UNKNOWN = "unknown";

    // ── OTel JSON Field Names ──────────────────────────────────────────────────
    private static final String FIELD_BATCHES = "batches";
    private static final String FIELD_SCOPE_SPANS = "scopeSpans";
    private static final String FIELD_INSTRUMENTATION_LIBRARY_SPANS = "instrumentationLibrarySpans";

    private static final String AUTH_BEARER = "Bearer ";
    private static final String AUTH_BASIC = "Basic ";

    // ── JSON Field Names ──────────────────────────────────────────────────────
    private static final String FIELD_SPAN_ID = "spanId";
    private static final String FIELD_SPAN_ID_ALT = "spanID";
    private static final String FIELD_TRACE_ID = "traceId";
    private static final String FIELD_TRACE_ID_ALT = "traceID";
    private static final String FIELD_PARENT_SPAN_ID = "parentSpanId";
    private static final String FIELD_PARENT_SPAN_ID_ALT = "parentSpanID";
    private static final String FIELD_NAME = "name";
    private static final String FIELD_START_TIME_UNIX_NANO = "startTimeUnixNano";
    private static final String FIELD_END_TIME_UNIX_NANO = "endTimeUnixNano";
    private static final String FIELD_DURATION_MS = "durationMs";
    private static final String FIELD_DURATION = "duration";
    private static final String FIELD_DURATION_NANOS = "durationNanos";
    private static final String FIELD_ROOT_TRACE_NAME = "rootTraceName";
    private static final String FIELD_ROOT_NAME = "rootName";
    private static final String FIELD_ROOT_SPAN_NAME = "rootSpanName";
    private static final String FIELD_ROOT_SERVICE_NAME = "rootServiceName";
    private static final String FIELD_SPAN_SETS = "spanSets";
    private static final String FIELD_ATTRIBUTES = "attributes";
    private static final String FIELD_KEY = "key";
    private static final String FIELD_VALUE = "value";
    private static final String FIELD_STRING_VALUE = "stringValue";
    private static final String FIELD_TRACES = "traces";
    private static final String FIELD_SCOPES = "scopes";
    private static final String FIELD_TAGS = "tags";
    private static final String FIELD_TAG_NAMES = "tagNames";
    private static final String FIELD_TAG_VALUES = "tagValues";
    private static final String FIELD_SPANS = "spans";

    // ── HTTP Header Names ──────────────────────────────────────────────────────
    private static final String HEADER_ACCEPT        = "Accept";
    private static final String HEADER_AUTHORIZATION = "Authorization";

    // ── Query Parameter Fragments ──────────────────────────────────────────────
    private static final String QUERY_PARAM_END   = "&end=";
    private static final String QUERY_PARAM_LIMIT = "&limit=";

    private final MonitoringProperties.TempoProps cfg;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String authHeader;

    /** True when we should use the direct Tempo HTTP API. */
    private final boolean useDirectApi;

    public TempoService(MonitoringProperties props) {
        this.cfg = props.getTempo();
        this.httpClient = MonitoringHttpClientFactory.build(cfg.getTimeoutSeconds());
        this.authHeader = buildAuthHeader(cfg.getToken(), cfg.getUsername(), cfg.getPassword());
        // Prefer direct Tempo URL if configured; fall back to Grafana proxy
        this.useDirectApi = cfg.getBaseUrl() != null && !cfg.getBaseUrl().isBlank();
        if (useDirectApi) {
            log.info("TempoService: using direct Tempo API at {}", cfg.getBaseUrl());
        } else if (cfg.getGrafanaUrl() != null && !cfg.getGrafanaUrl().isBlank()) {
            log.info("TempoService: using Grafana proxy at {}", cfg.getGrafanaUrl());
        } else {
            log.warn("TempoService: neither tempo.base-url nor tempo.grafana-url is configured – Tempo disabled");
        }
    }

    /**
     * Fetch recent traces from Tempo for the last {@code windowSeconds} seconds.
     *
     * @param windowSeconds how far back to look
     * @return list of monitoring entries (may be empty on error or when disabled)
     */
    public List<MonitoringEntry> fetchLatest(int windowSeconds) {
        return fetchLatest(windowSeconds, null);
    }

    /**
     * Fetch traces from Tempo for an explicit time range [from, to].
     *
     * <p>This is the preferred method for agent flows and any caller that already
     * tracks a {@code lastExecuted} cursor, because it passes the exact epoch-second
     * boundaries to Tempo's {@code /api/search?start=&end=} parameters instead of
     * recomputing them relative to {@code now}.
     *
     * @param from          start of the time window (inclusive)
     * @param to            end of the time window (inclusive)
     * @param traceqlQuery  optional TraceQL query string; null/blank = all traces
     * @return list of monitoring entries (may be empty on error or when disabled)
     */
    public List<MonitoringEntry> fetchRange(Instant from, Instant to, String traceqlQuery) {
        if (!cfg.isEnabled()) {
            return Collections.emptyList();
        }

        long startEpoch = from.getEpochSecond();
        long endEpoch   = to.getEpochSecond();

        String url = buildUrl(startEpoch, endEpoch, traceqlQuery);
        if (url == null) {
            return Collections.emptyList();
        }

        log.debug("Tempo fetchRange: GET {}", url);

        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();

            if (authHeader != null) {
                reqBuilder.header(HEADER_AUTHORIZATION, authHeader);
            }

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.warn("Tempo returned HTTP {} for URL {}: {}", response.statusCode(), url,
                        response.body().length() > 300 ? response.body().substring(0, 300) : response.body());
                return Collections.emptyList();
            }

            log.debug("Tempo fetchRange response ({} bytes): {}", response.body().length(),
                    response.body().length() > 200 ? response.body().substring(0, 200) : response.body());
            return parseTraces(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Tempo fetchRange interrupted: {}", e.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Tempo fetchRange failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Fetch individual spans from Tempo for the given time range using the
     * {@code spss} (spans-per-span-set) parameter.
     *
     * <p>This calls {@code GET /api/search?spss=50&start=&end=&limit=&q=} which makes
     * Tempo return matching spans <em>inline</em> inside {@code traces[].spanSets[].spans[]}
     * instead of only trace-level summaries.  No secondary per-trace fetch is needed.
     *
     * <p>Each returned {@link MonitoringEntry} represents one span and carries:
     * <ul>
     *   <li>{@code traceId} – the parent trace ID</li>
     *   <li>{@code spanId}  – the individual span ID</li>
     *   <li>{@code rootSpanName} – the span name (from the span object)</li>
     *   <li>{@code spanJson} – the raw JSON of the span object (for LLM / filter use)</li>
     * </ul>
     *
     * @param from          start of the time window (inclusive)
     * @param to            end of the time window (inclusive)
     * @param traceqlQuery  TraceQL filter (e.g. {@code {name="sydafa.polycontext.generate"}});
     *                      null/blank = all spans
     * @param spss          maximum spans per span-set (Tempo default is 3; use 50–100 for agents)
     * @return list of span-level MonitoringEntry objects; empty on error or when disabled
     */
    public List<MonitoringEntry> fetchSpans(Instant from, Instant to, String traceqlQuery, int spss) {
        if (!cfg.isEnabled()) {
            return Collections.emptyList();
        }

        long startEpoch = from.getEpochSecond();
        long endEpoch   = to.getEpochSecond();

        String url = buildSpanUrl(startEpoch, endEpoch, traceqlQuery, spss);
        if (url == null) {
            return Collections.emptyList();
        }

        log.debug("Tempo fetchSpans: GET {}", url);

        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();

            if (authHeader != null) {
                reqBuilder.header(HEADER_AUTHORIZATION, authHeader);
            }

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.warn("Tempo fetchSpans returned HTTP {} for URL {}: {}", response.statusCode(), url,
                        response.body().length() > 300 ? response.body().substring(0, 300) : response.body());
                return Collections.emptyList();
            }

            log.debug("Tempo fetchSpans response ({} bytes): {}", response.body().length(),
                    response.body().length() > 200 ? response.body().substring(0, 200) : response.body());

            // Step 1: parse sparse spans from search response (no attributes yet)
            List<MonitoringEntry> sparseEntries = parseSpans(response.body());
            if (sparseEntries.isEmpty()) return sparseEntries;

            // Step 2: enrich each span with full attributes from the trace API.
            // The search response only returns spanID/name/startTime/duration — no attributes.
            // We group by traceId, fetch each unique trace once, then replace spanJson
            // with the full span JSON (including attributes) extracted from the trace.
            return enrichSpansWithTraceAttributes(sparseEntries);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Tempo fetchSpans interrupted: {}", e.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Tempo fetchSpans failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Enrich sparse span entries (from /api/search?spss=) with full span JSON
     * (including attributes) fetched from /api/traces/{traceId}.
     *
     * <p>Groups entries by traceId, fetches each unique trace once. Two cases:
     * <ol>
     *   <li>Entry has a spanId (from spanSets) → replace its spanJson with the full span JSON.</li>
     *   <li>Entry is a trace-level fallback (spanId=null/unknown, no spanSets in search response)
     *       → expand into one entry per span in the full trace, each with full span JSON.</li>
     * </ol>
     */
    private List<MonitoringEntry> enrichSpansWithTraceAttributes(List<MonitoringEntry> sparseEntries) {
        Map<String, List<MonitoringEntry>> byTrace = groupEntriesByTraceId(sparseEntries);
        List<MonitoringEntry> enriched = new ArrayList<>(sparseEntries.size());

        for (Map.Entry<String, List<MonitoringEntry>> traceGroup : byTrace.entrySet()) {
            String traceId = traceGroup.getKey();
            List<MonitoringEntry> traceEntries = traceGroup.getValue();

            if (DEFAULT_UNKNOWN.equals(traceId)) {
                enriched.addAll(traceEntries);
                continue;
            }
            enrichTraceGroup(traceId, traceEntries, enriched);
        }
        return enriched;
    }

    private Map<String, List<MonitoringEntry>> groupEntriesByTraceId(List<MonitoringEntry> entries) {
        Map<String, List<MonitoringEntry>> byTrace = new java.util.LinkedHashMap<>();
        for (MonitoringEntry e : entries) {
            String tid = e.getTraceId() != null ? e.getTraceId() : DEFAULT_UNKNOWN;
            byTrace.computeIfAbsent(tid, k -> new ArrayList<>()).add(e);
        }
        return byTrace;
    }

    private void enrichTraceGroup(String traceId, List<MonitoringEntry> traceEntries, List<MonitoringEntry> enriched) {
        String rawTrace = fetchRawTrace(traceId);
        if (rawTrace == null || rawTrace.isBlank()) {
            log.debug("enrichSpansWithTraceAttributes: could not fetch trace {}, keeping sparse spans", traceId);
            enriched.addAll(traceEntries);
            return;
        }

        log.debug("enrichSpansWithTraceAttributes: fetched trace {} ({} bytes) for {} entries",
                traceId, rawTrace.length(), traceEntries.size());

        Map<String, String> spanJsonByHexId = extractAllSpansByHexId(rawTrace);

        for (MonitoringEntry e : traceEntries) {
            enrichEntry(e, traceId, spanJsonByHexId, enriched);
        }
    }

    private void enrichEntry(MonitoringEntry e, String traceId, Map<String, String> spanJsonByHexId, List<MonitoringEntry> enriched) {
        String hexSpanId = e.getSpanId();
        boolean isTraceLevelFallback = hexSpanId == null || hexSpanId.isBlank() || DEFAULT_UNKNOWN.equals(hexSpanId);

        if (isTraceLevelFallback) {
            expandTraceLevelEntry(e, traceId, spanJsonByHexId, enriched);
        } else {
            String fullSpanJson = spanJsonByHexId.get(hexSpanId.toLowerCase());
            if (fullSpanJson != null) {
                enriched.add(e.toBuilder().spanJson(fullSpanJson).build());
                log.debug("enrichSpansWithTraceAttributes: enriched span {} with {} bytes of full JSON",
                        hexSpanId, fullSpanJson.length());
            } else {
                log.debug("enrichSpansWithTraceAttributes: span {} not found in trace {}, keeping sparse",
                        hexSpanId, traceId);
                enriched.add(e);
            }
        }
    }

    private void expandTraceLevelEntry(MonitoringEntry template, String traceId, Map<String, String> spanJsonByHexId, List<MonitoringEntry> enriched) {
        if (spanJsonByHexId.isEmpty()) {
            enriched.add(template);
        } else {
            for (Map.Entry<String, String> spanEntry : spanJsonByHexId.entrySet()) {
                enriched.add(buildSpanEntry(template, traceId, spanEntry.getKey(), spanEntry.getValue()));
            }
            log.debug("enrichSpansWithTraceAttributes: expanded trace {} into {} span entries",
                    traceId, spanJsonByHexId.size());
        }
    }

    /**
     * Build a MonitoringEntry for a single span extracted from a full OTel trace.
     * Parses span metadata (name, startTime, duration) from the full span JSON
     * and copies trace-level metadata from the template entry.
     */
    private MonitoringEntry buildSpanEntry(MonitoringEntry template, String traceId,
                                           String hexSpanId, String fullSpanJson) {
        // Parse span metadata from the full OTel span JSON
        String spanName = template.getRootSpanName();
        long durationMs = template.getDurationMs() != null ? template.getDurationMs() : 0;
        Instant spanTs = template.getEpochMillis() > 0
                ? Instant.ofEpochMilli(template.getEpochMillis())
                : Instant.now();

        try {
            JsonNode span = mapper.readTree(fullSpanJson);
            String parsedName = span.path(FIELD_NAME).asText(null);
            if (parsedName != null && !parsedName.isBlank()) spanName = parsedName;

            String startNsStr = span.path(FIELD_START_TIME_UNIX_NANO).asText(null);
            spanTs = parseStartTimeNano(startNsStr, spanTs);

            String endNsStr = span.path(FIELD_END_TIME_UNIX_NANO).asText(null);
            durationMs = parseDurationMs(startNsStr, endNsStr, durationMs);
        } catch (Exception ex) {
            log.debug("buildSpanEntry: could not parse span JSON for {}: {}", hexSpanId, ex.getMessage());
        }

        return MonitoringEntry.builder()
                .source(MonitoringEntry.Source.TEMPO)
                .traceId(traceId)
                .spanId(hexSpanId)
                .rootSpanName(spanName)
                .durationMs(durationMs)
                .timestamp(spanTs.toString())
                .epochMillis(spanTs.toEpochMilli())
                .message("Span: " + spanName + " (" + durationMs + "ms)")
                .level(MonitoringEntry.Level.TRACE)
                .labels(template.getLabels() != null ? template.getLabels() : Map.of())
                .spanJson(fullSpanJson)
                .build();
    }

    private Instant parseStartTimeNano(String startNsStr, Instant fallback) {
        if (startNsStr == null || startNsStr.isBlank()) return fallback;
        try {
            long startNs = Long.parseLong(startNsStr);
            return Instant.ofEpochSecond(startNs / 1_000_000_000L,
                    (int) (startNs % 1_000_000_000L));
        } catch (NumberFormatException e) {
            log.trace("parseStartTimeNano: invalid value '{}': {}", startNsStr, e.getMessage());
            return fallback;
        }
    }

    private long parseDurationMs(String startNsStr, String endNsStr, long fallbackMs) {
        if (startNsStr == null || startNsStr.isBlank()) return fallbackMs;
        if (endNsStr == null || endNsStr.isBlank()) return fallbackMs;
        try {
            long startNs = Long.parseLong(startNsStr);
            long endNs = Long.parseLong(endNsStr);
            return (endNs - startNs) / 1_000_000L;
        } catch (NumberFormatException e) {
            log.trace("parseDurationMs: invalid nano values start='{}' end='{}': {}",
                    startNsStr, endNsStr, e.getMessage());
            return fallbackMs;
        }
    }

    /**
     * Extract ALL spans from a full OTel trace JSON, returning a map of
     * hex-spanId (lowercase) → normalized span JSON string.
     *
     * <p>The trace API returns {@code spanId} and {@code traceId} as base64. This method:
     * <ol>
     *   <li>Converts each base64 spanId to hex for use as the map key.</li>
     *   <li>Normalizes the span JSON by replacing base64 {@code spanId}/{@code traceId}/
     *       {@code parentSpanId} fields with their hex equivalents so the LLM sees
     *       human-readable hex IDs instead of base64 strings.</li>
     * </ol>
     */
    private Map<String, String> extractAllSpansByHexId(String traceJson) {
        Map<String, String> result = new java.util.LinkedHashMap<>();
        if (traceJson == null || traceJson.isBlank()) return result;
        try {
            JsonNode root = mapper.readTree(traceJson);
            JsonNode batches = root.path(FIELD_BATCHES);
            if (!batches.isArray()) return result;
            for (JsonNode batch : batches) {
                extractSpansFromBatch(batch, result);
            }
        } catch (Exception e) {
            log.warn("extractAllSpansByHexId failed: {}", e.getMessage());
        }
        return result;
    }

    private void extractSpansFromBatch(JsonNode batch, Map<String, String> result) {
        JsonNode spanGroups = selectSpanGroups(batch);
        if (!spanGroups.isArray()) return;

        for (JsonNode group : spanGroups) {
            JsonNode spans = group.path(FIELD_SPANS);
            if (!spans.isArray()) continue;

            for (JsonNode span : spans) {
                addNormalizedSpanToResult(span, result);
            }
        }
    }

    private void addNormalizedSpanToResult(JsonNode span, Map<String, String> result) {
        String base64SpanId = span.path(FIELD_SPAN_ID).asText(span.path(FIELD_SPAN_ID_ALT).asText(""));
        if (base64SpanId.isBlank()) return;

        String hexKey = base64ToHex(base64SpanId);
        if (hexKey == null) return;

        String normalizedJson = normalizeSpanIds(span);
        result.put(hexKey.toLowerCase(), normalizedJson);
    }

    /**
     * Normalize an OTel span JSON node by converting base64-encoded ID fields
     * ({@code spanId}, {@code traceId}, {@code parentSpanId}) to lowercase hex strings.
     *
     * <p>This makes the JSON human-readable for the LLM — instead of
     * {@code "spanId": "7PxJ/7FUDG0="} it produces {@code "spanId": "ecfc49ffb1540c6d"}.
     */
    private String normalizeSpanIds(JsonNode span) {
        try {
            com.fasterxml.jackson.databind.node.ObjectNode copy =
                    (com.fasterxml.jackson.databind.node.ObjectNode) mapper.readTree(mapper.writeValueAsString(span));

            for (String field : new String[]{FIELD_SPAN_ID, FIELD_SPAN_ID_ALT, FIELD_TRACE_ID, FIELD_TRACE_ID_ALT, FIELD_PARENT_SPAN_ID, FIELD_PARENT_SPAN_ID_ALT}) {
                JsonNode val = copy.get(field);
                if (val != null && val.isTextual() && !val.asText().isBlank()) {
                    String hex = base64ToHex(val.asText());
                    if (hex != null) {
                        copy.put(field, hex);
                    }
                }
            }
            return mapper.writeValueAsString(copy);
        } catch (Exception e) {
            return span.toString();
        }
    }

    /**
     * Convert a base64-encoded span ID to lowercase hex string.
     * Returns null if the input is not valid base64.
     */
    private static String base64ToHex(String base64) {
        try {
            byte[] bytes = java.util.Base64.getDecoder().decode(base64);
            return java.util.HexFormat.of().formatHex(bytes);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Fetch the raw JSON string for a single trace by its traceId from Tempo.
     *
     * <p>Uses the {@code GET /api/traces/{traceId}} endpoint which returns the full
     * OpenTelemetry trace with all spans and their attributes.
     *
     * @param traceId the Tempo trace ID (hex string)
     * @return raw JSON string, or null on error / when disabled
     */
    public String fetchRawTrace(String traceId) {
        if (!cfg.isEnabled()) return null;
        if (traceId == null || traceId.isBlank()) return null;

        String url = buildTraceUrl(traceId.trim());
        if (url == null) return null;

        log.debug("Tempo fetchRawTrace: GET {}", url);
        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();
            if (authHeader != null) reqBuilder.header(HEADER_AUTHORIZATION, authHeader);

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                log.debug("Tempo trace {} not found (404)", traceId);
                return null;
            }
            if (response.statusCode() != 200) {
                log.warn("Tempo returned HTTP {} for trace {}", response.statusCode(), traceId);
                return null;
            }
            return response.body();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Tempo fetchRawTrace interrupted for {}: {}", traceId, e.getMessage());
            return null;
        } catch (Exception e) {
            log.warn("Tempo fetchRawTrace failed for {}: {}", traceId, e.getMessage());
            return null;
        }
    }

    /**
     * Fetch the raw JSON of a single span from a trace, identified by traceId + hex spanId.
     *
     * <p>Fetches the full OTel trace via {@code GET /api/traces/{traceId}}, then walks
     * {@code batches[].scopeSpans[].spans[]} to find the span whose {@code spanId} field
     * (stored as base64 in the trace) matches the provided hex spanId.
     *
     * <p>The Tempo search API returns {@code spanID} as hex (e.g. {@code 569d0a2629e235d8});
     * the trace API returns {@code spanId} as base64 (e.g. {@code Vp0KJiniNdg=}).
     * This method converts hex→base64 for matching transparently.
     *
     * @param traceId   the Tempo trace ID (hex string, e.g. {@code bb6a702cb7c72980297f0466da0a9809})
     * @param hexSpanId the Tempo span ID in hex format (e.g. {@code 569d0a2629e235d8})
     * @return the raw JSON of the matching span object, or null when not found / disabled
     */
    public String fetchRawSpan(String traceId, String hexSpanId) {
        if (!cfg.isEnabled()) return null;
        if (traceId == null || traceId.isBlank()) return null;
        if (hexSpanId == null || hexSpanId.isBlank()) return null;

        String rawTrace = fetchRawTrace(traceId.trim());
        if (rawTrace == null || rawTrace.isBlank()) return null;

        return extractSpanByHexId(rawTrace, hexSpanId.trim().toLowerCase());
    }

    /**
     * Extract a single span JSON object from a full OTel trace JSON by matching hex spanId.
     *
     * <p>The trace API returns {@code spanId} as base64-encoded bytes. This method converts
     * the target hex spanId to base64 for comparison, and also tries direct hex comparison
     * as a fallback (some Tempo versions may return hex directly).
     */
    private String extractSpanByHexId(String traceJson, String hexSpanId) {
        if (traceJson == null || traceJson.isBlank()) return null;
        try {
            String base64SpanId = hexToBase64(hexSpanId);

            JsonNode root = mapper.readTree(traceJson);
            JsonNode batches = root.path(FIELD_BATCHES);
            if (!batches.isArray()) return null;

            for (JsonNode batch : batches) {
                JsonNode match = findSpanInBatch(batch, base64SpanId, hexSpanId);
                if (match != null) return mapper.writeValueAsString(match);
            }
            log.debug("extractSpanByHexId: span {} not found in trace", hexSpanId);
            return null;
        } catch (Exception e) {
            log.warn("extractSpanByHexId failed for {}: {}", hexSpanId, e.getMessage());
            return null;
        }
    }

    private String hexToBase64(String hexSpanId) {
        try {
            byte[] bytes = java.util.HexFormat.of().parseHex(hexSpanId);
            return java.util.Base64.getEncoder().encodeToString(bytes);
        } catch (Exception ignored) {
            return null;
        }
    }

    private JsonNode findSpanInBatch(JsonNode batch, String base64SpanId, String hexSpanId) {
        JsonNode spanGroups = selectSpanGroups(batch);
        if (!spanGroups.isArray()) return null;

        for (JsonNode group : spanGroups) {
            JsonNode spans = group.path(FIELD_SPANS);
            if (!spans.isArray()) continue;

            for (JsonNode span : spans) {
                String sid = span.path(FIELD_SPAN_ID).asText(span.path(FIELD_SPAN_ID_ALT).asText(""));
                if (sid.equals(base64SpanId) || sid.equalsIgnoreCase(hexSpanId)) {
                    return span;
                }
            }
        }
        return null;
    }

    /**
     * Run a live Tempo search query and return the first matching trace ID and span ID.
     *
     * <p>Executes {@code GET /api/search?q=&start=&end=&limit=1&spss=1} and returns the
     * first trace + first span found. Useful for the "Test JSON Filter" UI when the user
     * doesn't know the exact trace/span IDs.
     *
     * @param traceqlQuery optional TraceQL filter (e.g. {@code {resource.service.name="foo"}});
     *                     null/blank = all traces
     * @param from         start of the time window (inclusive); null = now minus 1 hour
     * @param to           end of the time window (inclusive); null = now
     * @return map with keys {@code traceId} and {@code spanId}, or empty map when nothing found
     */
    public Map<String, String> findFirstSpan(String traceqlQuery, Instant from, Instant to) {
        if (!cfg.isEnabled()) return Collections.emptyMap();

        long[] window = resolveTimeWindow(from, to);
        String qParam = encodeQParam(traceqlQuery);
        String url = buildFindFirstSpanUrl(window[0], window[1], qParam);
        if (url == null) return Collections.emptyMap();

        log.debug("Tempo findFirstSpan: GET {}", url);
        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();
            if (authHeader != null) reqBuilder.header(HEADER_AUTHORIZATION, authHeader);

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.warn("Tempo findFirstSpan returned HTTP {} for URL {}", response.statusCode(), url);
                return Collections.emptyMap();
            }

            JsonNode root = mapper.readTree(response.body());
            JsonNode tracesNode = root.isArray() ? root : root.path(FIELD_TRACES);
            if (!tracesNode.isArray() || tracesNode.isEmpty()) return Collections.emptyMap();

            JsonNode firstTrace = tracesNode.get(0);
            String traceId = extractFirstTraceId(firstTrace);
            if (traceId == null || traceId.isBlank()) return Collections.emptyMap();

            String spanId = extractFirstSpanIdFromSpanSets(firstTrace);
            if (spanId == null || spanId.isBlank()) {
                spanId = extractFirstSpanIdFromFullTrace(traceId);
            }
            if (spanId == null || spanId.isBlank()) return Collections.emptyMap();

            Map<String, String> result = new java.util.LinkedHashMap<>();
            result.put(FIELD_TRACE_ID, traceId);
            result.put(FIELD_SPAN_ID, spanId);
            return result;

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Tempo findFirstSpan interrupted: {}", e.getMessage());
            return Collections.emptyMap();
        } catch (Exception e) {
            log.warn("Tempo findFirstSpan failed: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    private long[] resolveTimeWindow(Instant from, Instant to) {
        Instant effectiveTo = to != null ? to : Instant.now();
        Instant effectiveFrom = from != null ? from : effectiveTo.minusSeconds(3600);
        return new long[]{effectiveFrom.getEpochSecond(), effectiveTo.getEpochSecond()};
    }

    private String encodeQParam(String traceqlQuery) {
        return (traceqlQuery != null && !traceqlQuery.isBlank())
                ? "&q=" + java.net.URLEncoder.encode(traceqlQuery.trim(), java.nio.charset.StandardCharsets.UTF_8)
                : "";
    }

    private String buildFindFirstSpanUrl(long startEpoch, long endEpoch, String qParam) {
        if (useDirectApi) {
            return cfg.getBaseUrl() + "/api/search?start=" + startEpoch + QUERY_PARAM_END + endEpoch
                    + "&limit=1&spss=1" + qParam;
        }
        String grafanaUrl = cfg.getGrafanaUrl();
        if (grafanaUrl == null || grafanaUrl.isBlank()) return null;
        return grafanaUrl + cfg.getGrafanaProxyPath() + cfg.getDatasourceUid()
                + "/api/search?start=" + startEpoch + QUERY_PARAM_END + endEpoch
                + "&limit=1&spss=1" + qParam;
    }

    private String extractFirstTraceId(JsonNode firstTrace) {
        return firstTrace.path(FIELD_TRACE_ID_ALT).asText(firstTrace.path(FIELD_TRACE_ID).asText(null));
    }

    private String extractFirstSpanIdFromSpanSets(JsonNode firstTrace) {
        JsonNode spanSets = firstTrace.path(FIELD_SPAN_SETS);
        if (spanSets.isArray() && !spanSets.isEmpty()) {
            JsonNode spans = spanSets.get(0).path(FIELD_SPANS);
            if (spans.isArray() && !spans.isEmpty()) {
                return spans.get(0).path(FIELD_SPAN_ID_ALT).asText(spans.get(0).path(FIELD_SPAN_ID).asText(null));
            }
        }
        return null;
    }

    private String extractFirstSpanIdFromFullTrace(String traceId) {
        String rawTrace = fetchRawTrace(traceId);
        if (rawTrace == null || rawTrace.isBlank()) return null;
        Map<String, String> allSpans = extractAllSpansByHexId(rawTrace);
        if (allSpans.isEmpty()) return null;
        return allSpans.keySet().iterator().next();
    }

    /**
     * Fetch a single trace by its traceId from Tempo and return all span names found in it.
     *
     * @param traceId the Tempo trace ID (hex string)
     * @return list of all unique span names found in the trace; empty on error or when disabled
     */
    public List<String> fetchSpanNamesForTrace(String traceId) {
        if (!cfg.isEnabled()) {
            return Collections.emptyList();
        }
        if (traceId == null || traceId.isBlank()) {
            return Collections.emptyList();
        }

        String url = buildTraceUrl(traceId.trim());
        if (url == null) {
            return Collections.emptyList();
        }

        log.debug("Tempo fetchTrace: GET {}", url);

        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();

            if (authHeader != null) {
                reqBuilder.header(HEADER_AUTHORIZATION, authHeader);
            }

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 404) {
                log.debug("Tempo trace {} not found (404)", traceId);
                return Collections.emptyList();
            }
            if (response.statusCode() != 200) {
                log.warn("Tempo returned HTTP {} for trace {}: {}", response.statusCode(), traceId,
                        response.body().length() > 200 ? response.body().substring(0, 200) : response.body());
                return Collections.emptyList();
            }

            return parseSpanNamesFromTrace(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Tempo fetchSpanNamesForTrace interrupted for {}: {}", traceId, e.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Tempo fetchTrace failed for {}: {}", traceId, e.getMessage());
            return Collections.emptyList();
        }
    }


    /**
     * Fetch recent traces from Tempo for the last {@code windowSeconds} seconds,
     * optionally filtered by a TraceQL query.
     *
     * @param windowSeconds how far back to look
     * @param traceqlQuery  optional TraceQL query string (e.g. {@code {resource.service.name="foo"}});
     *                      when null or blank, all traces in the window are returned
     * @return list of monitoring entries (may be empty on error or when disabled)
     */
    public List<MonitoringEntry> fetchLatest(int windowSeconds, String traceqlQuery) {
        if (!cfg.isEnabled()) {
            return Collections.emptyList();
        }

        Instant now = Instant.now();
        Instant start = now.minusSeconds(windowSeconds);
        long startEpoch = start.getEpochSecond();
        long endEpoch = now.getEpochSecond();

        String url = buildUrl(startEpoch, endEpoch, traceqlQuery);
        if (url == null) {
            return Collections.emptyList();
        }

        log.debug("Tempo fetch: GET {}", url);

        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();

            if (authHeader != null) {
                reqBuilder.header(HEADER_AUTHORIZATION, authHeader);
            }

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.warn("Tempo returned HTTP {} for URL {}: {}", response.statusCode(), url,
                        response.body().length() > 300 ? response.body().substring(0, 300) : response.body());
                return Collections.emptyList();
            }

            log.debug("Tempo response ({} bytes): {}", response.body().length(),
                    response.body().length() > 200 ? response.body().substring(0, 200) : response.body());
            return parseTraces(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Tempo fetch interrupted: {}", e.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Tempo fetch failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    // ── Tag / label discovery ─────────────────────────────────────────────────

    /**
     * Fetch all known tag (attribute) names from Tempo's search/tag discovery API.
     *
     * <p>Uses the v1 endpoint ({@code /api/search/tags}) which is supported by all
     * Tempo versions. The response format is {@code {"tagNames": [...]}}.
     * If the v1 response is empty or fails, tries the v2 endpoint
     * ({@code /api/v2/search/tags?scope=all}) as a fallback.
     *
     * @return sorted list of tag names; empty when Tempo is disabled or unreachable
     */
    public List<String> fetchTagNames() {
        if (!cfg.isEnabled()) return Collections.emptyList();

        // Use a short timeout for tag discovery (3 s) to avoid blocking the UI
        int tagTimeoutSec = Math.min(cfg.getTimeoutSeconds(), 5);

        // Try v1 first — universally supported
        String v1Url = buildTagsUrl(false);
        if (v1Url != null) {
            List<String> v1Result = doFetchTagNames(v1Url, false, tagTimeoutSec);
            if (!v1Result.isEmpty()) return v1Result;
        }

        // Fall back to v2 (Tempo ≥ 2.x)
        String v2Url = buildTagsUrl(true);
        if (v2Url != null) {
            return doFetchTagNames(v2Url, true, tagTimeoutSec);
        }

        return Collections.emptyList();
    }

    /**
     * Fetch all known values for a specific Tempo tag name.
     *
     * <p>Uses {@code GET /api/search/tag/{tagName}/values} (v1).
     *
     * @param tagName the tag name (e.g. {@code service.name}, {@code http.method})
     * @return sorted list of distinct values; empty when Tempo is disabled or unreachable
     */
    public List<String> fetchTagValues(String tagName) {
        if (!cfg.isEnabled()) return Collections.emptyList();
        if (tagName == null || tagName.isBlank()) return Collections.emptyList();

        String encodedTag;
        try {
            encodedTag = URLEncoder.encode(tagName.trim(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            encodedTag = tagName.trim();
        }

        int tagTimeoutSec = Math.min(cfg.getTimeoutSeconds(), 5);

        // Try v1 first
        String v1Url = buildTagValuesUrl(encodedTag, false);
        if (v1Url != null) {
            List<String> v1Result = doFetchTagValues(v1Url, tagTimeoutSec);
            if (!v1Result.isEmpty()) return v1Result;
        }

        // Fall back to v2
        String v2Url = buildTagValuesUrl(encodedTag, true);
        if (v2Url != null) {
            return doFetchTagValues(v2Url, tagTimeoutSec);
        }

        return Collections.emptyList();
    }

    private List<String> doFetchTagNames(String url, boolean isV2, int timeoutSec) {
        log.debug("Tempo fetchTagNames: GET {}", url);
        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();
            if (authHeader != null) reqBuilder.header(HEADER_AUTHORIZATION, authHeader);

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.debug("Tempo tags endpoint {} returned HTTP {}", url, response.statusCode());
                return Collections.emptyList();
            }

            return parseTagNames(response.body(), isV2);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.debug("Tempo fetchTagNames interrupted for {}: {}", url, e.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.debug("Tempo fetchTagNames failed for {}: {}", url, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<String> doFetchTagValues(String url, int timeoutSec) {
        log.debug("Tempo fetchTagValues: GET {}", url);
        try {
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(timeoutSec))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();
            if (authHeader != null) reqBuilder.header(HEADER_AUTHORIZATION, authHeader);

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.debug("Tempo tag values endpoint {} returned HTTP {}", url, response.statusCode());
                return Collections.emptyList();
            }

            return parseTagValues(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.debug("Tempo fetchTagValues interrupted for {}: {}", url, e.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.debug("Tempo fetchTagValues failed for {}: {}", url, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Parse tag names from Tempo's tag discovery response.
     *
     * <p>v1 format: {@code {"tagNames": ["service.name", "http.method", ...]}}
     * <p>v2 format: {@code {"scopes": [{"name": "resource", "tags": [{"name": "service.name"}]}, ...]}}
     */
    private List<String> parseTagNames(String json, boolean isV2) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        List<String> names;
        try {
            JsonNode root = mapper.readTree(json);
            names = isV2 ? parseTagNamesV2(root) : parseTagNamesFlat(root);
        } catch (Exception e) {
            log.warn("Failed to parse Tempo tag names: {}", e.getMessage());
            return Collections.emptyList();
        }
        Collections.sort(names);
        return names;
    }

    private List<String> parseTagNamesV2(JsonNode root) {
        JsonNode scopes = root.path(FIELD_SCOPES);
        if (scopes.isArray()) {
            List<String> names = parseTagNamesFromScopes(scopes);
            if (!names.isEmpty()) return names;
        }
        return parseTagNamesFlat(root);
    }

    private List<String> parseTagNamesFromScopes(JsonNode scopes) {
        List<String> names = new ArrayList<>();
        for (JsonNode scope : scopes) {
            JsonNode tags = scope.path(FIELD_TAGS);
            if (tags.isArray()) {
                for (JsonNode tag : tags) {
                    String name = tag.path(FIELD_NAME).asText(null);
                    if (name != null && !name.isBlank() && !names.contains(name)) {
                        names.add(name);
                    }
                }
            }
        }
        return names;
    }

    private List<String> parseTagNamesFlat(JsonNode root) {
        List<String> names = new ArrayList<>();
        JsonNode tagNames = root.path(FIELD_TAG_NAMES);
        if (tagNames.isArray()) {
            for (JsonNode t : tagNames) {
                String name = t.asText(null);
                if (name != null && !name.isBlank()) names.add(name);
            }
        }
        return names;
    }

    /**
     * Parse tag values from Tempo's tag values response.
     *
     * <p>v1 format: {@code {"tagValues": ["value1", "value2", ...]}}
     * <p>v2 format: {@code {"tagValues": [{"type": "string", "value": "value1"}, ...]}}
     */
    private List<String> parseTagValues(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        List<String> values = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(json);
            JsonNode tagValues = root.path(FIELD_TAG_VALUES);
            if (!tagValues.isArray()) return Collections.emptyList();

            for (JsonNode tv : tagValues) {
                String v = extractTagValue(tv);
                if (v != null && !v.isBlank()) values.add(v);
            }
        } catch (Exception e) {
            log.warn("Failed to parse Tempo tag values: {}", e.getMessage());
        }
        Collections.sort(values);
        return values;
    }

    private String extractTagValue(JsonNode tv) {
        if (tv.isTextual()) return tv.asText(null);
        if (tv.isObject()) return tv.path(FIELD_VALUE).asText(null);
        return null;
    }

    private String buildTagsUrl(boolean v2) {
        String path = v2 ? cfg.getApiPathV2Tags() + "?scope=all" : cfg.getApiPathTags();
        if (useDirectApi) {
            return cfg.getBaseUrl() + path;
        }
        String grafanaUrl = cfg.getGrafanaUrl();
        if (grafanaUrl != null && !grafanaUrl.isBlank()) {
            return grafanaUrl + cfg.getGrafanaProxyPath() + cfg.getDatasourceUid() + path;
        }
        return null;
    }

    private String buildTagValuesUrl(String encodedTagName, boolean v2) {
        String path = v2
                ? cfg.getApiPathV2TagValues() + encodedTagName + "/values"
                : cfg.getApiPathTagValues() + encodedTagName + "/values";
        if (useDirectApi) {
            return cfg.getBaseUrl() + path;
        }
        String grafanaUrl = cfg.getGrafanaUrl();
        if (grafanaUrl != null && !grafanaUrl.isBlank()) {
            return grafanaUrl + cfg.getGrafanaProxyPath() + cfg.getDatasourceUid() + path;
        }
        return null;
    }

    // ── URL building ──────────────────────────────────────────────────────────

    /**
     * Build the URL to fetch a single trace by ID.
     * Returns {@code null} when neither URL is configured.
     */
    private String buildTraceUrl(String traceId) {
        if (useDirectApi) {
            return cfg.getBaseUrl() + "/api/traces/" + traceId;
        }
        String grafanaUrl = cfg.getGrafanaUrl();
        if (grafanaUrl != null && !grafanaUrl.isBlank()) {
            return grafanaUrl + cfg.getGrafanaProxyPath() + cfg.getDatasourceUid()
                    + "/api/traces/" + traceId;
        }
        return null;
    }

    /**
     * Build the search URL based on the configured access mode.
     * Returns {@code null} when neither URL is configured.
     *
     * @param traceqlQuery optional TraceQL query to append as {@code q=} parameter;
     *                     ignored when null or blank
     */
    private String buildUrl(long startEpoch, long endEpoch, String traceqlQuery) {
        String qParam = (traceqlQuery != null && !traceqlQuery.isBlank())
                ? "&q=" + java.net.URLEncoder.encode(traceqlQuery.trim(), java.nio.charset.StandardCharsets.UTF_8)
                : "";

        if (useDirectApi) {
            // Direct Tempo HTTP API: /api/search
            return cfg.getBaseUrl()
                    + "/api/search"
                    + "?start=" + startEpoch
                    + QUERY_PARAM_END + endEpoch
                    + QUERY_PARAM_LIMIT + cfg.getMaxTraces()
                    + qParam;
        }

        String grafanaUrl = cfg.getGrafanaUrl();
        if (grafanaUrl != null && !grafanaUrl.isBlank()) {
            // Grafana datasource proxy
            return grafanaUrl
                    + cfg.getGrafanaProxyPath() + cfg.getDatasourceUid() + "/api/search"
                    + "?start=" + startEpoch
                    + QUERY_PARAM_END + endEpoch
                    + QUERY_PARAM_LIMIT + cfg.getMaxTraces()
                    + qParam;
        }

        return null;
    }

    /**
     * Build the span-search URL with the {@code spss} parameter.
     * Adding {@code spss=N} makes Tempo return matching spans inline inside
     * {@code traces[].spanSets[].spans[]} instead of only trace-level summaries.
     *
     * @param spss         spans per span-set (e.g. 50)
     * @param traceqlQuery optional TraceQL filter; ignored when null or blank
     */
    private String buildSpanUrl(long startEpoch, long endEpoch, String traceqlQuery, int spss) {
        String qParam = (traceqlQuery != null && !traceqlQuery.isBlank())
                ? "&q=" + java.net.URLEncoder.encode(traceqlQuery.trim(), java.nio.charset.StandardCharsets.UTF_8)
                : "";
        String spssParam = "&spss=" + spss;

        if (useDirectApi) {
            return cfg.getBaseUrl()
                    + "/api/search"
                    + "?start=" + startEpoch
                    + QUERY_PARAM_END + endEpoch
                    + QUERY_PARAM_LIMIT + cfg.getMaxTraces()
                    + spssParam
                    + qParam;
        }

        String grafanaUrl = cfg.getGrafanaUrl();
        if (grafanaUrl != null && !grafanaUrl.isBlank()) {
            return grafanaUrl
                    + cfg.getGrafanaProxyPath() + cfg.getDatasourceUid() + "/api/search"
                    + "?start=" + startEpoch
                    + QUERY_PARAM_END + endEpoch
                    + QUERY_PARAM_LIMIT + cfg.getMaxTraces()
                    + spssParam
                    + qParam;
        }

        return null;
    }

    // ── Parsing ──────────────────────────────────────────────────────────────

    /**
     * Parse all unique span names from a full Tempo trace response.
     *
     * <p>The Tempo {@code /api/traces/{traceId}} endpoint returns an OTel JSON structure:
     * <pre>
     * {
     *   "batches": [{
     *     "instrumentationLibrarySpans": [{
     *       "spans": [{ "name": "sydafa.llm.call", ... }, ...]
     *     }]
     *   }]
     * }
     * </pre>
     */
    private List<String> parseSpanNamesFromTrace(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        List<String> names = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(json);
            JsonNode batches = root.path(FIELD_BATCHES);
            if (!batches.isArray()) return Collections.emptyList();

            for (JsonNode batch : batches) {
                collectSpanNamesFromBatch(batch, names);
            }
        } catch (Exception e) {
            log.warn("Failed to parse Tempo trace span names: {}", e.getMessage());
        }
        return names;
    }

    private void collectSpanNamesFromBatch(JsonNode batch, List<String> names) {
        JsonNode spanGroups = selectSpanGroups(batch);
        if (!spanGroups.isArray()) return;

        for (JsonNode group : spanGroups) {
            JsonNode spans = group.path(FIELD_SPANS);
            if (!spans.isArray()) continue;
            for (JsonNode span : spans) {
                String name = span.path(FIELD_NAME).asText(null);
                if (name != null && !name.isBlank() && !names.contains(name)) {
                    names.add(name);
                }
            }
        }
    }

    private JsonNode selectSpanGroups(JsonNode batch) {
        JsonNode spanGroups = batch.path(FIELD_SCOPE_SPANS);
        if (!spanGroups.isArray() || spanGroups.isEmpty()) {
            spanGroups = batch.path(FIELD_INSTRUMENTATION_LIBRARY_SPANS);
        }
        return spanGroups;
    }

    private List<MonitoringEntry> parseTraces(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        List<MonitoringEntry> entries = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(json);
            JsonNode tracesNode = resolveTracesNode(root);
            if (tracesNode.isMissingNode() || !tracesNode.isArray()) {
                log.debug("Tempo response has no 'traces' array – body: {}", json.length() > 200 ? json.substring(0, 200) : json);
                return Collections.emptyList();
            }
            for (JsonNode trace : tracesNode) {
                entries.add(parseTraceEntry(trace));
            }
        } catch (Exception e) {
            log.warn("Failed to parse Tempo response: {}", e.getMessage());
        }
        return entries;
    }

    private JsonNode resolveTracesNode(JsonNode root) {
        return root.isArray() ? root : root.path(FIELD_TRACES);
    }

    private MonitoringEntry parseTraceEntry(JsonNode trace) {
        String traceId = trace.path(FIELD_TRACE_ID_ALT).asText(null);
        if (traceId == null) traceId = trace.path(FIELD_TRACE_ID).asText(DEFAULT_UNKNOWN);

        String rootSpanName = trace.path(FIELD_ROOT_TRACE_NAME).asText(null);
        if (rootSpanName == null || rootSpanName.isBlank()) {
            rootSpanName = trace.path(FIELD_ROOT_NAME).asText(null);
        }
        if (rootSpanName == null || rootSpanName.isBlank()) {
            rootSpanName = trace.path(FIELD_ROOT_SPAN_NAME).asText(DEFAULT_UNKNOWN);
        }
        String rootServiceName = trace.path(FIELD_ROOT_SERVICE_NAME).asText(null);

        long durationMs = trace.path(FIELD_DURATION_MS).asLong(
                trace.path(FIELD_DURATION).asLong(0));

        Instant ts = parseTraceTimestamp(trace, FIELD_START_TIME_UNIX_NANO, Instant.now());

        return MonitoringEntry.ofTempo(traceId, rootSpanName, rootServiceName, durationMs, ts);
    }

    private Instant parseTraceTimestamp(JsonNode node, String fieldName, Instant fallback) {
        long startNs = node.path(fieldName).asLong(0);
        if (startNs > 0) {
            return Instant.ofEpochSecond(startNs / 1_000_000_000L, (int) (startNs % 1_000_000_000L));
        }
        return fallback;
    }

    /**
     * Parse span-level entries from a Tempo {@code /api/search?spss=N} response.
     *
     * <p>When {@code spss} is set, Tempo includes a {@code spanSets} array inside each
     * trace object.  Each span-set contains the matching spans with their attributes:
     * <pre>
     * {
     *   "traces": [{
     *     "traceID": "abc...",
     *     "rootServiceName": "sydafa-generator",
     *     "spanSets": [{
     *       "spans": [{
     *         "spanID": "def...",
     *         "startTimeUnixNano": "...",
     *         "durationNanos": "...",
     *         "attributes": [{"key":"name","value":{"stringValue":"..."}}]
     *       }],
     *       "matched": 1
     *     }]
     *   }]
     * }
     * </pre>
     *
     * <p>Each returned {@link MonitoringEntry} represents one span and carries
     * {@code traceId}, {@code spanId}, {@code rootSpanName} (span name attribute),
     * and {@code spanJson} (the raw span JSON for downstream filtering/LLM use).
     */
    private List<MonitoringEntry> parseSpans(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        List<MonitoringEntry> entries = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(json);
            JsonNode tracesNode = root.isArray() ? root : root.path(FIELD_TRACES);
            if (tracesNode.isMissingNode() || !tracesNode.isArray()) {
                log.debug("Tempo parseSpans: no 'traces' array – body: {}",
                        json.length() > 200 ? json.substring(0, 200) : json);
                return Collections.emptyList();
            }

            for (JsonNode trace : tracesNode) {
                String traceId = trace.path(FIELD_TRACE_ID_ALT).asText(null);
                if (traceId == null) traceId = trace.path(FIELD_TRACE_ID).asText(DEFAULT_UNKNOWN);

                String rootServiceName = trace.path(FIELD_ROOT_SERVICE_NAME).asText(null);
                Instant traceTs = parseTraceTimestamp(trace, FIELD_START_TIME_UNIX_NANO, Instant.now());

                JsonNode spanSets = trace.path(FIELD_SPAN_SETS);
                if (!spanSets.isArray() || spanSets.isEmpty()) {
                    entries.add(parseTraceLevelFallbackEntry(trace, traceId, rootServiceName, traceTs));
                    continue;
                }
                entries.addAll(parseSpansFromSpanSets(spanSets, traceId, rootServiceName, traceTs));
            }
        } catch (Exception e) {
            log.warn("Failed to parse Tempo spans response: {}", e.getMessage());
        }
        log.debug("Tempo parseSpans: {} span entries parsed", entries.size());
        return entries;
    }

    private MonitoringEntry parseTraceLevelFallbackEntry(JsonNode trace, String traceId, String rootServiceName, Instant traceTs) {
        String rootSpanName = trace.path(FIELD_ROOT_TRACE_NAME).asText(
                trace.path(FIELD_ROOT_NAME).asText(
                        trace.path(FIELD_ROOT_SPAN_NAME).asText(DEFAULT_UNKNOWN)));
        long durationMs = trace.path(FIELD_DURATION_MS).asLong(trace.path(FIELD_DURATION).asLong(0));
        return MonitoringEntry.ofTempo(traceId, rootSpanName, rootServiceName, durationMs, traceTs);
    }

    private List<MonitoringEntry> parseSpansFromSpanSets(JsonNode spanSets, String traceId, String rootServiceName, Instant traceTs) {
        List<MonitoringEntry> entries = new ArrayList<>();
        for (JsonNode spanSet : spanSets) {
            JsonNode spans = spanSet.path(FIELD_SPANS);
            if (!spans.isArray()) continue;

            for (JsonNode span : spans) {
                entries.add(parseSpanEntry(span, traceId, rootServiceName, traceTs));
            }
        }
        return entries;
    }

    private MonitoringEntry parseSpanEntry(JsonNode span, String traceId, String rootServiceName, Instant traceTs) {
        String spanId = span.path(FIELD_SPAN_ID_ALT).asText(null);
        if (spanId == null) spanId = span.path(FIELD_SPAN_ID).asText(DEFAULT_UNKNOWN);

        String spanName = extractSpanName(span);

        Instant spanTs = parseTraceTimestamp(span, FIELD_START_TIME_UNIX_NANO, traceTs);

        long durationNanos = span.path(FIELD_DURATION_NANOS).asLong(0);
        long durationMs = durationNanos / 1_000_000L;

        String spanJson;
        try {
            spanJson = mapper.writeValueAsString(span);
        } catch (Exception ex) {
            spanJson = span.toString();
        }

        return buildSpanMonitoringEntry(traceId, spanId, spanName, durationMs, spanTs, rootServiceName, spanJson);
    }

    private String extractSpanName(JsonNode span) {
        String spanName = span.path(FIELD_NAME).asText(null);
        if (spanName != null && !spanName.isBlank()) return spanName;

        JsonNode attrs = span.path(FIELD_ATTRIBUTES);
        if (attrs.isArray()) {
            for (JsonNode attr : attrs) {
                if (FIELD_NAME.equals(attr.path(FIELD_KEY).asText(null))) {
                    return attr.path(FIELD_VALUE).path(FIELD_STRING_VALUE).asText(null);
                }
            }
        }
        return DEFAULT_UNKNOWN;
    }

    private MonitoringEntry buildSpanMonitoringEntry(String traceId, String spanId, String spanName,
                                                       long durationMs, Instant spanTs, String rootServiceName, String spanJson) {
        return MonitoringEntry.builder()
                .source(MonitoringEntry.Source.TEMPO)
                .traceId(traceId)
                .spanId(spanId)
                .rootSpanName(spanName)
                .durationMs(durationMs)
                .timestamp(spanTs.toString())
                .epochMillis(spanTs.toEpochMilli())
                .message("Span: " + spanName + " (" + durationMs + "ms)")
                .level(MonitoringEntry.Level.TRACE)
                .labels(rootServiceName != null ? Map.of("service", rootServiceName) : Map.of())
                .spanJson(spanJson)
                .build();
    }

    // ── Auth ─────────────────────────────────────────────────────────────────

    /**
     * Build auth header: Bearer token takes priority over Basic Auth.
     */
    private static String buildAuthHeader(String token, String username, String password) {
        if (token != null && !token.isBlank()) {
            return AUTH_BEARER + token;
        }
        if (username != null && !username.isBlank() && password != null && !password.isBlank()) {
            String credentials = username + ":" + password;
            return AUTH_BASIC + Base64.getEncoder().encodeToString(
                    credentials.getBytes(StandardCharsets.UTF_8));
        }
        return null;
    }
}
