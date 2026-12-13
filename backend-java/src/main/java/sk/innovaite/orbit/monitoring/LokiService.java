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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Polls Loki HTTP API for real-time log data.
 *
 * <p>Mirrors the logic from panoptus/ashlin-monitoring/src/collectors/loki.py:
 * <ul>
 *   <li>Uses {@code /loki/api/v1/query_range} with nanosecond timestamps.</li>
 *   <li>Supports Basic Auth via environment-backed credentials.</li>
 *   <li>Parses log level from JSON log lines or keyword search.</li>
 *   <li>Uses {@code java.net.http.HttpClient} (built-in since Java 11, no extra dependency).</li>
 * </ul>
 */
@Slf4j
@Service
public class LokiService {

    // ── HTTP Headers ───────────────────────────────────────────────────────────
    private static final String HEADER_ACCEPT        = "Accept";
    private static final String HEADER_AUTHORIZATION = "Authorization";
    private static final String CONTENT_TYPE_JSON    = "application/json";
    private static final String AUTH_BASIC           = "Basic ";

    // ── Loki API Response Values ─────────────────────────────────────────────
    private static final String LOKI_STATUS_SUCCESS = "success";
    private static final String LOKI_RESULT_TYPE_STREAMS = "streams";

    // ── JSON Field Names ─────────────────────────────────────────────────────
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_DATA = "data";
    private static final String FIELD_RESULT_TYPE = "resultType";
    private static final String FIELD_RESULT = "result";
    private static final String FIELD_STREAM = "stream";
    private static final String FIELD_VALUES = "values";

    private final MonitoringProperties.LokiProps cfg;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String authHeader;

    public LokiService(MonitoringProperties props) {
        this.cfg = props.getLoki();
        this.httpClient = MonitoringHttpClientFactory.build(cfg.getTimeoutSeconds());
        this.authHeader = buildBasicAuth(cfg.getUsername(), cfg.getPassword());
    }

    /**
     * Fetch the latest log entries from Loki for the last {@code windowSeconds} seconds.
     *
     * @param windowSeconds how far back to look (e.g. 30 for the last 30 s)
     * @return list of monitoring entries (may be empty on error)
     */
    public List<MonitoringEntry> fetchLatest(int windowSeconds) {
        if (!cfg.isEnabled() || cfg.getBaseUrl().isBlank()) {
            return Collections.emptyList();
        }

        Instant now = Instant.now();
        Instant start = now.minusSeconds(windowSeconds);
        return fetchRange(cfg.getDefaultQuery(), start, now, cfg.getMaxLines());
    }

    /**
     * Fetch log entries from Loki for a specific time range using a custom LogQL query.
     *
     * @param logQuery  LogQL query string (not URL-encoded)
     * @param from      start of the time range (inclusive)
     * @param to        end of the time range (inclusive)
     * @param maxLines  maximum number of log lines to return
     * @return list of monitoring entries (may be empty on error)
     */
    public List<MonitoringEntry> fetchRange(String logQuery, Instant from, Instant to, int maxLines) {
        if (!cfg.isEnabled() || cfg.getBaseUrl().isBlank()) {
            return Collections.emptyList();
        }

        String startNs = toNanos(from);
        String endNs = toNanos(to);

        try {
            String query = URLEncoder.encode(logQuery, StandardCharsets.UTF_8);
            String url = cfg.getBaseUrl()
                    + "/loki/api/v1/query_range"
                    + "?query=" + query
                    + "&start=" + startNs
                    + "&end=" + endNs
                    + "&limit=" + maxLines
                    + "&direction=backward";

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
                log.warn("Loki returned HTTP {}", response.statusCode());
                return Collections.emptyList();
            }

            return parseStreams(response.body());
        } catch (InterruptedException e) {
            log.warn("Loki fetch failed: {}", e.getMessage());
            Thread.currentThread().interrupt();
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Loki fetch failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Fetch all distinct label names known to Loki (calls {@code /loki/api/v1/labels}).
     *
     * @return sorted list of label names, or empty list on error
     */
    public List<String> fetchLabelNames() {
        if (!cfg.isEnabled() || cfg.getBaseUrl().isBlank()) {
            return Collections.emptyList();
        }
        try {
            String url = cfg.getBaseUrl() + "/loki/api/v1/labels";
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();
            if (authHeader != null) reqBuilder.header(HEADER_AUTHORIZATION, authHeader);

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Loki /labels returned HTTP {}", response.statusCode());
                return Collections.emptyList();
            }
            JsonNode root = mapper.readTree(response.body());
            List<String> names = new ArrayList<>();
            root.path(FIELD_DATA).forEach(n -> names.add(n.asText()));
            names.sort(String::compareTo);
            return names;
        } catch (InterruptedException e) {
            log.warn("Loki fetchLabelNames failed: {}", e.getMessage());
            Thread.currentThread().interrupt();
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Loki fetchLabelNames failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Fetch all distinct values for a given label name
     * (calls {@code /loki/api/v1/label/{name}/values}).
     *
     * @param labelName the label key (e.g. "service_name", "environment")
     * @return sorted list of values, or empty list on error
     */
    public List<String> fetchLabelValues(String labelName) {
        if (!cfg.isEnabled() || cfg.getBaseUrl().isBlank()) {
            return Collections.emptyList();
        }
        try {
            String url = cfg.getBaseUrl() + "/loki/api/v1/label/"
                    + URLEncoder.encode(labelName, StandardCharsets.UTF_8) + "/values";
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();
            if (authHeader != null) reqBuilder.header(HEADER_AUTHORIZATION, authHeader);

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Loki /label/{}/values returned HTTP {}", labelName, response.statusCode());
                return Collections.emptyList();
            }
            JsonNode root = mapper.readTree(response.body());
            List<String> values = new ArrayList<>();
            root.path(FIELD_DATA).forEach(n -> values.add(n.asText()));
            values.sort(String::compareTo);
            return values;
        } catch (InterruptedException e) {
            log.warn("Loki fetchLabelValues({}) failed: {}", labelName, e.getMessage());
            Thread.currentThread().interrupt();
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Loki fetchLabelValues({}) failed: {}", labelName, e.getMessage());
            return Collections.emptyList();
        }
    }

    // ── Parsing ──────────────────────────────────────────────────────────────

    private List<MonitoringEntry> parseStreams(String json) {
        if (json == null) return Collections.emptyList();
        List<MonitoringEntry> entries = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(json);
            if (!LOKI_STATUS_SUCCESS.equals(root.path(FIELD_STATUS).asText())) return entries;

            JsonNode data = root.path(FIELD_DATA);
            if (!LOKI_RESULT_TYPE_STREAMS.equals(data.path(FIELD_RESULT_TYPE).asText())) return entries;

            for (JsonNode stream : data.path(FIELD_RESULT)) {
                Map<String, String> labels = new LinkedHashMap<>();
                stream.path(FIELD_STREAM).fields()
                        .forEachRemaining(f -> labels.put(f.getKey(), f.getValue().asText()));

                for (JsonNode valuePair : stream.path(FIELD_VALUES)) {
                    if (valuePair.size() < 2) continue;
                    String tsNs = valuePair.get(0).asText();
                    String logLine = valuePair.get(1).asText();

                    long epochNs = Long.parseLong(tsNs);
                    Instant ts = Instant.ofEpochSecond(epochNs / 1_000_000_000L,
                            (int) (epochNs % 1_000_000_000L));

                    String level = parseLevel(logLine);
                    Map<String, Object> structured = parseStructured(logLine);

                    entries.add(MonitoringEntry.ofLoki(logLine, level, labels, ts, structured));
                }
            }
        } catch (Exception e) {
            log.warn("Failed to parse Loki response: {}", e.getMessage());
        }
        return entries;
    }

    /** Extract log level from JSON log line or keyword search (mirrors Python implementation). */
    private String parseLevel(String logLine) {
        try {
            JsonNode node = mapper.readTree(logLine);
            if (node.isObject()) {
                String level = node.path("level").asText(null);
                if (level == null) level = node.path("severity").asText(null);
                if (level != null && !level.isBlank()) return level.toLowerCase();
            }
        } catch (Exception ignored) { /* not JSON */ }

        String lower = logLine.toLowerCase();
        if (lower.contains("error") || lower.contains("fatal")) return "error";
        if (lower.contains("warn")) return "warning";
        if (lower.contains("debug")) return "debug";
        return "info";
    }

    /** Try to parse structured fields from a JSON log line. */
    private Map<String, Object> parseStructured(String logLine) {
        try {
            JsonNode node = mapper.readTree(logLine);
            if (node.isObject()) {
                Map<String, Object> result = new LinkedHashMap<>();
                node.fields().forEachRemaining(f -> result.put(f.getKey(), f.getValue().asText()));
                return result;
            }
        } catch (Exception ignored) { /* not JSON */ }
        return Collections.emptyMap();
    }

    private static String toNanos(Instant instant) {
        return String.valueOf(instant.getEpochSecond() * 1_000_000_000L + instant.getNano());
    }

    private static String buildBasicAuth(String username, String password) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            return null;
        }
        String credentials = username + ":" + password;
        return AUTH_BASIC + Base64.getEncoder().encodeToString(
                credentials.getBytes(StandardCharsets.UTF_8));
    }
}
