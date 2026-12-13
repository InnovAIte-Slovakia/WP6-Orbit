package sk.innovaite.orbit.monitoring;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import sk.innovaite.orbit.config.MonitoringProperties;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import javax.net.ssl.SSLException;


@Slf4j
@Service
public class OpenSearchService {

    private static final String KEYWORD_SUFFIX = ".keyword";
    private static final int FIELD_VALUES_LIMIT = 50;
    private static final String HEADER_AUTHORIZATION = "Authorization";
    private static final String HEADER_ACCEPT = "Accept";
    private static final String CONTENT_TYPE_JSON = "application/json";
    private static final String FIELD_TIMESTAMP = "@timestamp";

    private final MonitoringProperties.OpenSearchProps cfg;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();
    /** Strict parser for user-supplied query clauses: trailing garbage after the JSON value is an error. */
    private final ObjectMapper strictMapper = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final String authHeader;

    public OpenSearchService(MonitoringProperties props) {
        this.cfg = props.getOpenSearch();
        // Shared monitoring client: JVM trust store (+ optional ORBIT_TLS_CA_CERT_PATH CA),
        // trust-all only on explicit opt-in (orbit.trustAllCerts=true).
        this.httpClient = MonitoringHttpClientFactory.build(cfg.getTimeoutSeconds());
        this.authHeader = buildAuthHeader();
    }

    /**
     * Lenient variant for background polling: errors are logged and an empty list is returned.
     */
    public List<MonitoringEntry> fetchLatest(int windowSeconds) {
        if (!isConfigured()) return Collections.emptyList();
        Instant now = Instant.now();
        Instant from = now.minusSeconds(windowSeconds);
        return fetchRange(cfg.getDefaultIndex(), cfg.getDefaultQuery(), from, now, cfg.getMaxHits());
    }

    /**
     * Lenient variant for background polling (SSE stream): errors are logged and an empty list
     * is returned so that one failed poll does not break the stream. Use
     * {@link #searchRange} when the caller needs to know why a search failed.
     */
    public List<MonitoringEntry> fetchRange(String index, String queryJson,
                                            Instant from, Instant to, int maxHits) {
        if (!isConfigured()) return Collections.emptyList();
        try {
            return searchRange(index, queryJson, from, to, maxHits);
        } catch (OpenSearchException e) {
            log.warn("OpenSearch fetch failed: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    /**
     * Runs a time-bounded search.
     *
     * @throws OpenSearchException when OpenSearch is disabled, the query is invalid, or the
     *         request fails (message is safe to show to users)
     */
    public List<MonitoringEntry> searchRange(String index, String queryJson,
                                             Instant from, Instant to, int maxHits) {
        requireConfigured();
        String body;
        try {
            body = buildSearchBody(queryJson, from, to, maxHits);
        } catch (IOException e) {
            throw new OpenSearchException(HttpStatus.BAD_REQUEST,
                    "Invalid OpenSearch query: " + truncate(e.getMessage()));
        }
        HttpRequest request = requestBuilder(indexUrl(index, "_search"))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        return parseHits(execute(request, "search on '" + index + "'").body());
    }

    /**
     * Lists non-hidden index names.
     *
     * @throws OpenSearchException when OpenSearch is disabled or the request fails
     */
    public List<String> fetchIndexNames() {
        requireConfigured();
        String url = baseUrl() + "/_cat/indices?h=index&s=index&format=json";
        JsonNode arr = readJson(execute(requestBuilder(url).GET().build(), "index listing").body());

        List<String> names = new ArrayList<>();
        arr.forEach(node -> names.add(node.path("index").asText()));
        return names.stream()
                .filter(n -> !n.startsWith("."))
                .sorted()
                .collect(Collectors.toList());
    }

    /**
     * Lists flattened (dotted) field names of the given index pattern, derived from
     * {@code GET /{index}/_mapping}.
     *
     * @throws OpenSearchException when OpenSearch is disabled or the request fails
     */
    public List<String> fetchFieldNames(String index) {
        requireConfigured();
        String idx = (index == null || index.isBlank()) ? cfg.getDefaultIndex() : index;
        HttpResponse<String> response =
                execute(requestBuilder(indexUrl(idx, "_mapping")).GET().build(), "mapping of '" + idx + "'");
        return extractFieldNames(readJson(response.body()));
    }

    /**
     * Returns the top 50 values of a field using a {@code terms} aggregation. When the field is
     * of type {@code text}, the {@code .keyword} sub-field is aggregated instead.
     *
     * @throws OpenSearchException when OpenSearch is disabled or the request fails; if the field
     *         cannot be aggregated at all the original OpenSearch reason is reported
     */
    public List<String> fetchFieldValues(String index, String field) {
        requireConfigured();
        String idx = (index == null || index.isBlank()) ? cfg.getDefaultIndex() : index;

        OpenSearchException firstFailure = null;
        List<String> values = Collections.emptyList();
        try {
            values = runTermsAggregation(idx, field);
        } catch (OpenSearchException e) {
            // 4xx is expected for text fields without fielddata - fall back to .keyword below
            if (!e.isUpstreamClientError()) throw e;
            firstFailure = e;
        }
        if (values.isEmpty() && !field.endsWith(KEYWORD_SUFFIX)) {
            try {
                values = runTermsAggregation(idx, field + KEYWORD_SUFFIX);
            } catch (OpenSearchException e) {
                if (!e.isUpstreamClientError()) throw e;
                if (firstFailure != null) throw firstFailure;
            }
        }
        return values;
    }

    private List<String> runTermsAggregation(String index, String field) {
        String body;
        try {
            body = buildTermsAggBody(field);
        } catch (IOException e) {
            throw new OpenSearchException(HttpStatus.BAD_REQUEST, "Invalid field name");
        }
        HttpRequest request = requestBuilder(indexUrl(index, "_search"))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = execute(request, "values of '" + field + "'");

        List<String> values = new ArrayList<>();
        for (JsonNode bucket : readJson(response.body()).path("aggregations").path("values").path("buckets")) {
            JsonNode key = bucket.path("key_as_string").isMissingNode()
                    ? bucket.path("key") : bucket.path("key_as_string");
            values.add(key.asText());
        }
        return values;
    }

    String buildTermsAggBody(String field) throws IOException {
        ObjectNode root = mapper.createObjectNode();
        root.put("size", 0);
        root.putObject("query").putObject("match_all");
        ObjectNode terms = root.putObject("aggs")
                .putObject("values").putObject("terms");
        terms.put("field", field);
        terms.put("size", FIELD_VALUES_LIMIT);
        return mapper.writeValueAsString(root);
    }

    private boolean isConfigured() {
        return cfg.isEnabled() && !cfg.getBaseUrl().isBlank();
    }

    private void requireConfigured() {
        if (!isConfigured()) {
            throw new OpenSearchException(HttpStatus.SERVICE_UNAVAILABLE,
                    "OpenSearch is disabled or not configured (monitoring.opensearch.enabled / OPENSEARCH_URL)");
        }
    }

    /**
     * Sends the request and maps every failure to an {@link OpenSearchException} whose message
     * never contains the base URL or credentials.
     */
    private HttpResponse<String> execute(HttpRequest request, String what) {
        try {
            HttpResponse<String> response = send(request);
            if (response.statusCode() / 100 != 2) {
                throw upstreamError(response, what);
            }
            return response;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OpenSearchException(HttpStatus.BAD_GATEWAY, 0,
                    "OpenSearch request interrupted (" + what + ")", e);
        } catch (HttpTimeoutException e) {
            throw new OpenSearchException(HttpStatus.GATEWAY_TIMEOUT, 0,
                    "OpenSearch did not answer within " + cfg.getTimeoutSeconds() + "s (" + what + ")", e);
        } catch (IOException e) {
            if (hasCause(e, SSLException.class)) {
                throw new OpenSearchException(HttpStatus.BAD_GATEWAY, 0,
                        "TLS error while connecting to OpenSearch - check the server certificate / "
                                + "ORBIT_TLS_CA_CERT_PATH (" + what + ")", e);
            }
            throw new OpenSearchException(HttpStatus.BAD_GATEWAY, 0,
                    "Cannot reach OpenSearch (" + what + "): " + e.getClass().getSimpleName(), e);
        }
    }

    private OpenSearchException upstreamError(HttpResponse<String> response, String what) {
        int code = response.statusCode();
        if (code == 401 || code == 403) {
            return new OpenSearchException(HttpStatus.BAD_GATEWAY, code,
                    "OpenSearch rejected the configured credentials (HTTP " + code + ")", null);
        }
        String reason = upstreamReason(response.body());
        String message = "OpenSearch returned HTTP " + code + " for " + what
                + (reason.isBlank() ? "" : ": " + reason);
        HttpStatus status;
        if (code == 404) {
            status = HttpStatus.NOT_FOUND;
        } else if (code >= 400 && code < 500) {
            status = HttpStatus.BAD_REQUEST;
        } else {
            status = HttpStatus.BAD_GATEWAY;
        }
        return new OpenSearchException(status, code, message, null);
    }

    /** Extracts a short human readable reason from an OpenSearch error body ("" if none). */
    String upstreamReason(String body) {
        try {
            JsonNode err = mapper.readTree(body).path("error");
            if (err.isTextual()) return truncate(err.asText());
            String reason = err.path("root_cause").path(0).path("reason").asText("");
            if (reason.isBlank()) reason = err.path("reason").asText("");
            return truncate(reason);
        } catch (Exception e) {
            return "";
        }
    }

    private JsonNode readJson(String body) {
        try {
            return mapper.readTree(body);
        } catch (IOException e) {
            throw new OpenSearchException(HttpStatus.BAD_GATEWAY, 0, "OpenSearch returned an unreadable response", e);
        }
    }

    private static boolean hasCause(Throwable t, Class<? extends Throwable> type) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (type.isInstance(c)) return true;
        }
        return false;
    }

    private static String truncate(String s) {
        if (s == null) return "";
        String oneLine = s.replaceAll("\\s+", " ").trim();
        return oneLine.length() > 300 ? oneLine.substring(0, 300) + "..." : oneLine;
    }

    private String baseUrl() {
        return cfg.getBaseUrl().replaceAll("/+$", "");
    }

    private String indexUrl(String index, String suffix) {
        String encodedIndex = index.replace("*", "%2A");
        return baseUrl() + "/" + encodedIndex + "/" + suffix;
    }

    private HttpRequest.Builder requestBuilder(String url) {
        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(cfg.getTimeoutSeconds()))
                .header(HEADER_ACCEPT, CONTENT_TYPE_JSON)
                .header("Content-Type", CONTENT_TYPE_JSON);
        if (authHeader != null) req.header(HEADER_AUTHORIZATION, authHeader);
        return req;
    }

    private HttpResponse<String> send(HttpRequest request) throws IOException, InterruptedException {
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /**
     * Flattens an OpenSearch {@code _mapping} response into sorted dotted field paths.
     * Walks {@code properties} recursively, keeps leaf fields only (object parents are not listed)
     * and skips multi-field subfields ({@code fields}, e.g. {@code .keyword}).
     * The response may contain several indices; their fields are merged.
     */
    static List<String> extractFieldNames(JsonNode mappingResponse) {
        Set<String> names = new TreeSet<>();
        mappingResponse.fields().forEachRemaining(indexEntry ->
                collectFields(indexEntry.getValue().path("mappings").path("properties"), "", names));
        return new ArrayList<>(names);
    }

    private static void collectFields(JsonNode properties, String prefix, Set<String> out) {
        if (!properties.isObject()) return;
        properties.fields().forEachRemaining(entry -> {
            String path = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            JsonNode def = entry.getValue();
            JsonNode children = def.path("properties");
            if (children.isObject() && !children.isEmpty()) {
                collectFields(children, path, out);
            } else if (!path.endsWith(KEYWORD_SUFFIX)) {
                out.add(path);
            }
        });
    }

    /**
     * Builds the {@code _search} body with Jackson. {@code queryJson} must be a JSON object
     * (a single Query DSL clause); blank means "no extra clause". Invalid JSON is rejected
     * with {@link IOException} instead of being spliced into the request.
     */
    String buildSearchBody(String queryJson, Instant from, Instant to, int maxHits) throws IOException {
        ObjectNode root = mapper.createObjectNode();
        root.put("size", maxHits);
        root.putArray("sort").addObject().putObject(FIELD_TIMESTAMP).put("order", "desc");

        ObjectNode bool = root.putObject("query").putObject("bool");
        ArrayNode must = bool.putArray("must");
        if (queryJson != null && !queryJson.isBlank()) {
            JsonNode clause = strictMapper.readTree(queryJson);
            if (!clause.isObject()) {
                throw new IOException("OpenSearch query must be a JSON object");
            }
            must.add(clause);
        }
        ObjectNode range = bool.putArray("filter").addObject().putObject("range").putObject(FIELD_TIMESTAMP);
        range.put("gte", from.toString());
        range.put("lte", to.toString());
        return mapper.writeValueAsString(root);
    }

    private List<MonitoringEntry> parseHits(String json) {
        List<MonitoringEntry> result = new ArrayList<>();
        try {
            JsonNode root = mapper.readTree(json);
            for (JsonNode hit : root.path("hits").path("hits")) {
                JsonNode src = hit.path("_source");

                String tsStr = src.path("@timestamp").asText(null);
                Instant ts = (tsStr != null) ? Instant.parse(tsStr) : Instant.now();

                String message = src.path("message").asText(src.toString());

                String severity = src.path("severity").asText(
                        src.path("pan").path("pan_severity").asText("unknown"));

                Map<String, String> labels = new LinkedHashMap<>();
                safeLabel(labels, "hostname", src.path("hostname").asText(null));
                safeLabel(labels, "host", src.path("host").asText(null));
                safeLabel(labels, "appname", src.path("appname").asText(null));
                safeLabel(labels, "facility", src.path("facility").asText(null));
                safeLabel(labels, "device_vendor", src.path("device_vendor").asText(null));
                safeLabel(labels, "device_type", src.path("device_type").asText(null));
                safeLabel(labels, "dataset", src.path("data_stream").path("dataset").asText(null));
                safeLabel(labels, "index", hit.path("_index").asText(null));

                result.add(MonitoringEntry.ofOpenSearch(message, severity, labels, ts));
            }
        } catch (Exception e) {
            log.warn("Failed to parse OpenSearch response: {}", e.getMessage());
        }
        return result;
    }

    private void safeLabel(Map<String, String> map, String key, String value) {
        if (value != null && !value.isBlank() && !"null".equals(value)) map.put(key, value);
    }

    private String buildAuthHeader() {
        if (!cfg.getApiKey().isBlank()) {
            return "ApiKey " + cfg.getApiKey();
        }
        if (!cfg.getUsername().isBlank()) {
            String creds = cfg.getUsername() + ":" + cfg.getPassword();
            return "Basic " + Base64.getEncoder().encodeToString(creds.getBytes(StandardCharsets.UTF_8));
        }
        return null;
    }
}
