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
import java.util.Base64;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Polls Prometheus HTTP API v1 for real-time metric data.
 *
 * <p>Mirrors the logic from panoptus/ashlin-monitoring/src/collectors/prometheus.py:
 * <ul>
 *   <li>Uses {@code /api/v1/query} (instant query) for the latest values.</li>
 *   <li>Supports Basic Auth via environment-backed credentials.</li>
 *   <li>Uses {@code java.net.http.HttpClient} (built-in since Java 11, no extra dependency).</li>
 * </ul>
 */
@Slf4j
@Service
public class PrometheusService {

    // ── HTTP Headers ───────────────────────────────────────────────────────────
    private static final String CONTENT_TYPE_JSON = "application/json";
    private static final String AUTH_BASIC = "Basic ";
    private static final String HEADER_ACCEPT = "Accept";
    private static final String HEADER_AUTHORIZATION = "Authorization";

    // ── Prometheus API Response Values ───────────────────────────────────────
    private static final String PROMETHEUS_STATUS_SUCCESS = "success";
    private static final String PROMETHEUS_RESULT_TYPE_VECTOR = "vector";
    private static final String DEFAULT_UNKNOWN = "unknown";

    // ── JSON Field Names ─────────────────────────────────────────────────────
    private static final String FIELD_STATUS = "status";
    private static final String FIELD_DATA = "data";
    private static final String FIELD_RESULT_TYPE = "resultType";
    private static final String FIELD_RESULT = "result";
    private static final String FIELD_METRIC = "metric";
    private static final String FIELD_VALUE = "value";
    private static final String FIELD_METRIC_NAME = "__name__";

    private final MonitoringProperties.PrometheusProps cfg;
    private final MonitoringProperties.PrometheusProps cfgInfra;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();
    private final String authHeader;
    private final String authHeaderInfra;

    public PrometheusService(MonitoringProperties props) {
        this.cfg = props.getPrometheus();
        this.cfgInfra = props.getPrometheusInfra();
        this.httpClient = MonitoringHttpClientFactory.build(cfg.getTimeoutSeconds());
        this.authHeader = buildBasicAuth(cfg.getUsername(), cfg.getPassword());
        this.authHeaderInfra = buildBasicAuth(cfgInfra.getUsername(), cfgInfra.getPassword());
    }

    /**
     * Execute an instant PromQL query using the configured default query and return normalized entries.
     *
     * @return list of monitoring entries (may be empty on error)
     */
    public List<MonitoringEntry> fetchLatest() {
        if (!cfg.isEnabled() || cfg.getBaseUrl().isBlank()) {
            return Collections.emptyList();
        }
        return fetchWithQuery(cfg.getDefaultQuery());
    }

    /**
     * Execute an instant PromQL query with a custom expression and return normalized entries.
     * Used by agent flows with source == PROMETHEUS to run per-flow PromQL queries.
     * Queries the default (app) Prometheus instance.
     *
     * @param promql the PromQL expression to execute (not URL-encoded)
     * @return list of monitoring entries (may be empty on error or if disabled)
     */
    public List<MonitoringEntry> fetchWithQuery(String promql) {
        return fetchWithQuery(promql, "app");
    }

    /**
     * Execute an instant PromQL query against a specific Prometheus instance.
     * Used by agent flows with source == PROMETHEUS and a configured prometheusTarget.
     *
     * @param promql  the PromQL expression to execute (not URL-encoded)
     * @param target  "app" for the application Prometheus, "infra" for the infrastructure Prometheus
     * @return list of monitoring entries (may be empty on error or if disabled)
     */
    public List<MonitoringEntry> fetchWithQuery(String promql, String target) {
        MonitoringProperties.PrometheusProps activeCfg = resolveConfig(target);
        String activeAuthHeader = "infra".equalsIgnoreCase(target) ? authHeaderInfra : authHeader;

        if (!activeCfg.isEnabled() || activeCfg.getBaseUrl().isBlank()) {
            return Collections.emptyList();
        }
        if (promql == null || promql.isBlank()) {
            log.warn("PrometheusService.fetchWithQuery called with blank query – returning empty");
            return Collections.emptyList();
        }

        try {
            String query = URLEncoder.encode(promql, StandardCharsets.UTF_8);
            String url = activeCfg.getBaseUrl() + activeCfg.getApiPath() + "/query?query=" + query;

            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(activeCfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();

            if (activeAuthHeader != null) {
                reqBuilder.header(HEADER_AUTHORIZATION, activeAuthHeader);
            }

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() != 200) {
                log.warn("Prometheus [{}] returned HTTP {} for query: {}", target, response.statusCode(), promql);
                return Collections.emptyList();
            }

            return parseInstantResult(response.body());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Prometheus [{}] fetch interrupted for query '{}': {}", target, promql, e.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Prometheus [{}] fetch failed for query '{}': {}", target, promql, e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Resolve which PrometheusProps config to use based on the target string.
     * "infra" maps to the infrastructure Prometheus; everything else maps to the app Prometheus.
     */
    private MonitoringProperties.PrometheusProps resolveConfig(String target) {
        return "infra".equalsIgnoreCase(target) ? cfgInfra : cfg;
    }

    /**
     * Fetch all metric names known to Prometheus (calls {@code /api/v1/label/__name__/values}).
     *
     * @return sorted list of metric names, or empty list on error
     */
    public List<String> fetchMetricNames() {
        return fetchLabelValues(FIELD_METRIC_NAME);
    }

    /**
     * Fetch all distinct label names known to Prometheus (calls {@code /api/v1/labels}).
     *
     * @return sorted list of label names, or empty list on error
     */
    public List<String> fetchLabelNames() {
        if (!cfg.isEnabled() || cfg.getBaseUrl().isBlank()) {
            return Collections.emptyList();
        }
        try {
            String url = cfg.getBaseUrl() + cfg.getApiPath() + "/labels";
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();
            if (authHeader != null) reqBuilder.header(HEADER_AUTHORIZATION, authHeader);

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Prometheus /labels returned HTTP {}", response.statusCode());
                return Collections.emptyList();
            }
            JsonNode root = mapper.readTree(response.body());
            List<String> names = new ArrayList<>();
            root.path(FIELD_DATA).forEach(n -> names.add(n.asText()));
            names.sort(String::compareTo);
            return names;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Prometheus fetchLabelNames interrupted: {}", e.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Prometheus fetchLabelNames failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Fetch all distinct values for a given Prometheus label name
     * (calls {@code /api/v1/label/<name>/values}).
     *
     * @param labelName the label name (e.g. "job", "instance", "__name__")
     * @return sorted list of values, or empty list on error
     */
    public List<String> fetchLabelValues(String labelName) {
        if (!cfg.isEnabled() || cfg.getBaseUrl().isBlank()) {
            return Collections.emptyList();
        }
        try {
            String encodedLabel = URLEncoder.encode(labelName, StandardCharsets.UTF_8);
            String url = cfg.getBaseUrl() + cfg.getApiPath() + "/label/" + encodedLabel + "/values";
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                    .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                    .GET();
            if (authHeader != null) reqBuilder.header(HEADER_AUTHORIZATION, authHeader);

            HttpResponse<String> response = httpClient.send(
                    reqBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                log.warn("Prometheus /label/{}/values returned HTTP {}", labelName, response.statusCode());
                return Collections.emptyList();
            }
            JsonNode root = mapper.readTree(response.body());
            List<String> values = new ArrayList<>();
            root.path(FIELD_DATA).forEach(n -> values.add(n.asText()));
            values.sort(String::compareTo);
            return values;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("Prometheus fetchLabelValues({}) interrupted: {}", labelName, e.getMessage());
            return Collections.emptyList();
        } catch (Exception e) {
            log.warn("Prometheus fetchLabelValues({}) failed: {}", labelName, e.getMessage());
            return Collections.emptyList();
        }
    }

    // ── Parsing ──────────────────────────────────────────────────────────────

    private List<MonitoringEntry> parseInstantResult(String json) {
        if (json == null) return Collections.emptyList();
        List<MonitoringEntry> entries = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(json);
            if (!PROMETHEUS_STATUS_SUCCESS.equals(root.path(FIELD_STATUS).asText())) return entries;

            JsonNode data = root.path(FIELD_DATA);
            String resultType = data.path(FIELD_RESULT_TYPE).asText();

            if (PROMETHEUS_RESULT_TYPE_VECTOR.equals(resultType)) {
                for (JsonNode sample : data.path(FIELD_RESULT)) {
                    entries.add(parseSampleEntry(sample));
                }
            }
        } catch (Exception e) {
            log.warn("Failed to parse Prometheus response: {}", e.getMessage());
        }
        return entries;
    }

    private MonitoringEntry parseSampleEntry(JsonNode sample) {
        JsonNode metric = sample.path(FIELD_METRIC);
        JsonNode value  = sample.path(FIELD_VALUE);

        String metricName = metric.path(FIELD_METRIC_NAME).asText(DEFAULT_UNKNOWN);
        Map<String, String> labels = new LinkedHashMap<>();
        metric.fields().forEachRemaining(f -> {
            if (!FIELD_METRIC_NAME.equals(f.getKey())) {
                labels.put(f.getKey(), f.getValue().asText());
            }
        });

        double numValue = value.size() > 1 ? value.get(1).asDouble(0) : 0;
        long epochSec   = value.size() > 0 ? value.get(0).asLong() : Instant.now().getEpochSecond();
        Instant ts = Instant.ofEpochSecond(epochSec);

        return MonitoringEntry.ofPrometheus(metricName, labels, numValue, ts);
    }

    // ── Auth ─────────────────────────────────────────────────────────────────

    private static String buildBasicAuth(String username, String password) {
        if (username == null || username.isBlank() || password == null || password.isBlank()) {
            return null;
        }
        String credentials = username + ":" + password;
        return AUTH_BASIC + Base64.getEncoder().encodeToString(
                credentials.getBytes(StandardCharsets.UTF_8));
    }
}
