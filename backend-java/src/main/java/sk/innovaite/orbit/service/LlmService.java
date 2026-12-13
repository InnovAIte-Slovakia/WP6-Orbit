// Generated/modified by AI opencode, used model google/claude-sonnet-4-6
package sk.innovaite.orbit.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.context.Scope;
import io.opentelemetry.context.propagation.TextMapPropagator;
import io.opentelemetry.context.propagation.TextMapSetter;
import org.springframework.beans.factory.annotation.Autowired;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.net.ssl.X509TrustManager;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import sk.innovaite.orbit.config.MetricsConfig;
import sk.innovaite.orbit.config.TlsSupport;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.security.cert.X509Certificate;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

/**
 * Service for LLM integration using OpenAI-compatible API.
 * Supports multiple models with per-model health tracking and a switchable active model.
 */
@Slf4j
@Service
public class LlmService {

    private static final String MEDIA_TYPE_JSON = "application/json";
    private static final String AUTH_BEARER = "Bearer ";

    private static final TextMapSetter<Request.Builder> TRACE_SETTER =
            (builder, key, value) -> builder.header(key, value);

    public enum LlmStatus {
        PENDING, UP, DOWN
    }

    /**
     * Immutable snapshot of a single model's status, including an optional error message.
     */
    public record ModelStatus(String name, LlmStatus status, String errorMessage) {
        /** Convenience constructor for UP/PENDING (no error). */
        public ModelStatus(String name, LlmStatus status) {
            this(name, status, null);
        }
    }

    /**
     * Rolling statistics for a single LLM model (or aggregate across all models).
     * Call counts are derived from the rolling 60-second window for the per-minute rate,
     * and from Micrometer counters for cumulative totals.
     */
    public record ModelStats(
        long totalCalls,
        long successCalls,
        long errorCalls,
        double callsPerMinute,
        double avgDurationMs
    ) {}

    /**
     * Functional interface for status update callbacks.
     */
    @FunctionalInterface
    public interface StatusUpdateCallback {
        void updateStatus(String status);
    }

    // ── HTTP clients ──────────────────────────────────────────────────────────

    private final OkHttpClient httpClient;
    private final OkHttpClient healthCheckClient;
    private final ObjectMapper objectMapper;

    /** Global default timeout (ms) applied to models without an explicit override. */
    private final long defaultTimeoutMs;

    /** Per-model timeout overrides (ms), parsed from llm.api.model-timeouts. */
    private final Map<String, Long> modelTimeouts;

    /** Lazily built per-model client copies sharing the base client's connection pool/dispatcher. */
    private final Map<String, OkHttpClient> modelClients = new ConcurrentHashMap<>();

    // ── Metrics (injected after construction via @Autowired setter) ───────────
    @Autowired(required = false)
    private MetricsConfig metricsConfig;

    // ── Tracing (injected after construction via @Autowired setter) ───────────
    @Autowired(required = false)
    private OpenTelemetry openTelemetry;

    @Autowired(required = false)
    private TextMapPropagator textMapPropagator;

    /** Composite version string "bl-<backend-tag>_ui-<frontend-tag>" set by Helm via OTEL_SERVICE_VERSION. */
    @Value("${orbit.telemetry.service-version:bl-local_ui-local}")
    private String serviceVersion;

    private Tracer llmTracer;

    // ── Config ────────────────────────────────────────────────────────────────

    private final String apiUrl;
    private final String apiKey;
    private final int maxRetries;
    private final long retryDelayMs;

    /**
     * Max retries after a read/socket timeout (separate from maxRetries, which still applies to
     * 5xx / connection errors). A timed-out request keeps running server-side, so blind retries
     * only multiply wasted work.
     */
    @Value("${llm.api.max-timeout-retries:1}")
    private int maxTimeoutRetries = 1;

    /** All configured model names (immutable after construction). */
    private final List<String> allModels;

    /** Per-model cached health status (includes optional error message). */
    private final Map<String, AtomicReference<ModelStatus>> modelStatuses = new ConcurrentHashMap<>();

    /** Currently active model (used for LLM calls). May differ from primaryModel when auto-switched. */
    private final AtomicReference<String> activeModel = new AtomicReference<>();

    /**
     * The user-configured primary model. This is the model the user explicitly selected
     * (or the default at startup). When the primary model goes DOWN, the system auto-switches
     * to a fallback. When the primary comes back UP, it auto-switches back.
     */
    private final AtomicReference<String> primaryModel = new AtomicReference<>();

    /**
     * True when the system has automatically switched away from the primary model
     * because it was DOWN. False when the active model == primary model.
     */
    private volatile boolean autoSwitched;

    /**
     * Per-model rolling window of call timestamps (epoch ms) for the last 60 seconds.
     * Used to compute calls-per-minute without relying on Micrometer histogram buckets.
     */
    private final Map<String, ConcurrentLinkedDeque<Long>> callTimestamps = new ConcurrentHashMap<>();

    /**
     * Per-model cumulative success / error call counts.
     * Incremented in recordLlmCallMetric(); read in getModelStats().
     * Each array has exactly 2 elements: index 0 = success count, index 1 = error count.
     */
    private final Map<String, long[]> callCounts = new ConcurrentHashMap<>();

    /**
     * Per-model cumulative duration accumulator (ms) and sample count for average calculation.
     * Each array has exactly 2 elements: index 0 = total duration in ms, index 1 = sample count.
     */
    private final Map<String, long[]> durationAccum = new ConcurrentHashMap<>();

    // ── Constructor ───────────────────────────────────────────────────────────

    public LlmService(
            @Value("${llm.api.url}") String apiUrl,
            @Value("${llm.api.key:}") String apiKey,
            @Value("${llm.api.model}") String defaultModel,
            @Value("${llm.api.models:}") String modelsConfig,
            @Value("${llm.api.timeout:300000}") long timeout,
            @Value("${llm.api.model-timeouts:}") String modelTimeoutsConfig,
            @Value("${llm.api.max-retries:3}") int maxRetries,
            @Value("${llm.api.retry-delay-ms:2000}") long retryDelayMs
    ) {
        this.apiUrl = apiUrl;
        this.apiKey = apiKey;
        this.maxRetries = maxRetries;
        this.retryDelayMs = retryDelayMs;
        this.objectMapper = new ObjectMapper();
        this.defaultTimeoutMs = timeout;
        this.modelTimeouts = Collections.unmodifiableMap(parseModelTimeouts(modelTimeoutsConfig));

        // Build the model list: prefer the explicit list, fall back to the single model
        List<String> parsed = parseModels(modelsConfig);
        if (parsed.isEmpty()) {
            parsed = List.of(defaultModel);
        }
        this.allModels = Collections.unmodifiableList(parsed);

        // Initialise per-model status map and stats accumulators
        for (String m : allModels) {
            modelStatuses.put(m, new AtomicReference<>(new ModelStatus(m, LlmStatus.PENDING)));
            callTimestamps.put(m, new ConcurrentLinkedDeque<>());
            callCounts.put(m, new long[]{0L, 0L});
            durationAccum.put(m, new long[]{0L, 0L});
        }

        // Active model: use defaultModel if it is in the list, otherwise first in list
        String initial = allModels.contains(defaultModel) ? defaultModel : allModels.get(0);
        activeModel.set(initial);
        primaryModel.set(initial);

        this.httpClient = okHttpBuilder()
                .connectTimeout(timeout, TimeUnit.MILLISECONDS)
                .readTimeout(timeout, TimeUnit.MILLISECONDS)
                .writeTimeout(timeout, TimeUnit.MILLISECONDS)
                .build();

        this.healthCheckClient = okHttpBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
                .build();

        log.info("LlmService initialised – models: {}, active: {}, url: {}, timeout: {}ms, per-model timeouts: {}",
                allModels, initial, apiUrl, timeout, modelTimeouts);
    }

    /**
     * Effective LLM call timeout (ms) for a model: the per-model override from
     * {@code llm.api.model-timeouts} if present, otherwise the global {@code llm.api.timeout}.
     */
    public long getTimeoutMs(String model) {
        if (model == null) return defaultTimeoutMs;
        return modelTimeouts.getOrDefault(model, defaultTimeoutMs);
    }

    /**
     * SSE emitter lifetime (ms) for a model: long enough to cover the LLM call plus its timeout
     * retries, never less than 5 minutes.
     */
    public long getSseTimeoutMs(String model) {
        return Math.max(300_000L, getTimeoutMs(model) * (1L + Math.max(0, maxTimeoutRetries)));
    }

    /** Returns the HTTP client for a model; a cheap per-model copy when it has a timeout override. */
    private OkHttpClient clientForModel(String model) {
        Long override = model == null ? null : modelTimeouts.get(model);
        if (override == null) return httpClient;
        return modelClients.computeIfAbsent(model, m -> httpClient.newBuilder()
                .connectTimeout(override, TimeUnit.MILLISECONDS)
                .readTimeout(override, TimeUnit.MILLISECONDS)
                .writeTimeout(override, TimeUnit.MILLISECONDS)
                .build());
    }

    /** Parses "modelA=600000,modelB=900000" into a map; invalid entries are skipped with a warning. */
    private Map<String, Long> parseModelTimeouts(String raw) {
        Map<String, Long> result = new HashMap<>();
        if (raw == null || raw.isBlank()) return result;
        for (String entry : raw.split(",")) {
            String e = entry.trim();
            if (e.isEmpty()) continue;
            int idx = e.lastIndexOf('=');
            if (idx <= 0 || idx == e.length() - 1) {
                log.warn("Ignoring invalid llm.api.model-timeouts entry '{}' (expected model=millis)", e);
                continue;
            }
            try {
                long ms = Long.parseLong(e.substring(idx + 1).trim());
                if (ms <= 0) throw new NumberFormatException("must be > 0");
                result.put(e.substring(0, idx).trim(), ms);
            } catch (NumberFormatException ex) {
                log.warn("Ignoring invalid llm.api.model-timeouts entry '{}': {}", e, ex.getMessage());
            }
        }
        return result;
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    @PostConstruct
    public void triggerInitialHealthCheck() {
        Thread t = new Thread(this::runHealthCheckForAll, "llm-health-init");
        t.setDaemon(true);
        t.start();
    }

    @PostConstruct
    public void initTracing() {
        if (openTelemetry != null) {
            llmTracer = openTelemetry.getTracer("orbit-agent", serviceVersion);
        }
    }

    @Scheduled(fixedDelayString = "${llm.health.check-interval-ms:30000}")
    public void scheduledHealthCheck() {
        runHealthCheckForAll();
    }

    // ── Health checks ─────────────────────────────────────────────────────────

    /**
     * Run a health check for every configured model in parallel daemon threads,
     * then apply adaptive failover logic once all checks complete.
     */
    private void runHealthCheckForAll() {
        // Run all health checks in parallel and wait for them to finish
        List<Thread> threads = new ArrayList<>();
        for (String model : allModels) {
            Thread t = new Thread(() -> runHealthCheckForModel(model), "llm-health-" + model);
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        // Wait for all health checks to complete before applying failover logic
        Thread waiter = new Thread(() -> {
            for (Thread t : threads) {
                try { t.join(10_000); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
            }
            applyAdaptiveFailover();
        }, "llm-health-failover");
        waiter.setDaemon(true);
        waiter.start();
    }

    /**
     * Adaptive failover logic:
     * <ul>
     *   <li>If the primary model is UP and we are currently on a fallback → switch back to primary.</li>
     *   <li>If the active model is DOWN → find the first UP model and switch to it as a fallback.</li>
     * </ul>
     * This method is called after every health-check cycle.
     */
    private synchronized void applyAdaptiveFailover() {
        String primary = primaryModel.get();
        String current = activeModel.get();

        // Case 1: primary came back UP while we were on a fallback → restore primary
        if (autoSwitched && primary != null) {
            ModelStatus primaryStatus = modelStatuses.get(primary).get();
            if (primaryStatus.status() == LlmStatus.UP) {
                log.info("Primary LLM model '{}' is back UP – restoring from fallback '{}'", primary, current);
                activeModel.set(primary);
                autoSwitched = false;
                return;
            }
        }

        // Case 2: active model is DOWN → find first UP model as fallback
        ModelStatus currentStatus = modelStatuses.get(current).get();
        if (currentStatus.status() == LlmStatus.DOWN) {
            for (String candidate : allModels) {
                if (candidate.equals(current)) continue;
                ModelStatus cs = modelStatuses.get(candidate).get();
                if (cs.status() == LlmStatus.UP) {
                    log.warn("Active LLM model '{}' is DOWN – auto-switching to fallback '{}'", current, candidate);
                    activeModel.set(candidate);
                    autoSwitched = true;
                    return;
                }
            }
            log.warn("Active LLM model '{}' is DOWN and no UP fallback model found", current);
        }
    }

    /**
     * Probe the API endpoint for a specific model using a minimal POST request.
     * We send a tiny prompt so the server can validate the model name.
     * Captures the exact error reason (timeout, rate-limit, HTTP error body) for display in the UI.
     */
    private void runHealthCheckForModel(String model) {
        try {
            executeHealthCheck(model);
        } catch (SocketTimeoutException e) {
            String reason = "Connection timed out (health-check 5 s limit exceeded)";
            modelStatuses.get(model).set(new ModelStatus(model, LlmStatus.DOWN, reason));
            log.warn("Health check [{}] timed out: {}", model, e.getMessage());
        } catch (Exception e) {
            String reason = e.getClass().getSimpleName() + ": " + e.getMessage();
            modelStatuses.get(model).set(new ModelStatus(model, LlmStatus.DOWN, reason));
            log.warn("Health check [{}] failed: {}", model, e.getMessage());
        }
    }

    private void executeHealthCheck(String model) throws IOException {
        String body = String.format(
            "{\"model\":\"%s\",\"messages\":[{\"role\":\"user\",\"content\":\"ping\"}],\"max_tokens\":1}",
            model
        );
        Request.Builder rb = new Request.Builder()
                .url(apiUrl)
                .post(RequestBody.create(body, MediaType.parse(MEDIA_TYPE_JSON)));
        if (apiKey != null && !apiKey.isEmpty()) {
            rb.addHeader("Authorization", AUTH_BEARER + apiKey);
        }
        Request request = rb.build();

        try (Response response = healthCheckClient.newCall(request).execute()) {
            processHealthCheckResponse(model, response);
        }
    }

    private void processHealthCheckResponse(String model, Response response) throws IOException {
        boolean ok = response.isSuccessful() || response.code() == 405;
        if (ok) {
            modelStatuses.get(model).set(new ModelStatus(model, LlmStatus.UP));
            log.debug("Health check [{}]: UP (HTTP {})", model, response.code());
        } else {
            String errorBody = readBodyQuietly(response);
            String reason = extractErrorReason(response.code(), response.message(), errorBody);
            modelStatuses.get(model).set(new ModelStatus(model, LlmStatus.DOWN, reason));
            log.warn("Health check [{}]: DOWN (HTTP {}) – {}", model, response.code(), reason);
        }
    }

    private String readBodyQuietly(Response response) {
        try {
            ResponseBody body = response.body();
            if (body != null) {
                return body.string();
            }
        } catch (IOException ignored) {
            log.debug("Could not read health-check response body: {}", ignored.getMessage());
        }
        return "";
    }

    /**
     * Extract a human-readable error reason from an HTTP error response.
     * Handles OpenAI-compatible JSON error bodies ({"error":{"message":"...","type":"...","code":"..."}}).
     */
    private String extractErrorReason(int httpCode, String httpMessage, String errorBody) {
        if (errorBody != null && !errorBody.isBlank()) {
            try {
                JsonNode root = objectMapper.readTree(errorBody);
                String jsonReason = parseJsonErrorBody(root, httpCode);
                if (jsonReason != null) {
                    return jsonReason;
                }
            } catch (IOException ignored) {
                log.debug("Could not parse LLM error response body as JSON: {}", ignored.getMessage());
            }

            return buildRawBodyReason(httpCode, httpMessage, errorBody);
        }
        return LlmConstants.HTTP_PREFIX + httpCode + " " + httpMessage;
    }

    /**
     * Attempt to extract an error reason from the OpenAI-compatible {@code "error"} JSON node.
     * Returns {@code null} if the node has no usable {@code message} field.
     */
    private String parseOpenAiErrorNode(JsonNode errorNode, int httpCode) {
        String msg  = errorNode.path("message").asText(null);
        String type = errorNode.path("type").asText(null);
        String code = errorNode.path("code").asText(null);
        if (msg != null && !msg.isBlank()) {
            StringBuilder sb = new StringBuilder();
            sb.append(LlmConstants.HTTP_PREFIX).append(httpCode);
            if (type != null && !type.isBlank()) sb.append(" [").append(type).append("]");
            if (code != null && !code.isBlank()) sb.append(" (").append(code).append(")");
            sb.append(": ").append(msg.length() > 300 ? msg.substring(0, 300) + "…" : msg);
            return sb.toString();
        }
        return null;
    }

    /**
     * Attempt to extract an error reason from a parsed JSON error body.
     * Tries the OpenAI-style {@code "error"} node first, then the top-level {@code "message"} field.
     * Returns {@code null} if neither field is usable.
     */
    private String parseJsonErrorBody(JsonNode root, int httpCode) {
        JsonNode errorNode = root.path("error");
        if (!errorNode.isMissingNode()) {
            String reason = parseOpenAiErrorNode(errorNode, httpCode);
            if (reason != null) {
                return reason;
            }
        }
        String msg = root.path("message").asText(null);
        if (msg != null && !msg.isBlank()) {
            return LlmConstants.HTTP_PREFIX + httpCode + ": " +
                   (msg.length() > 300 ? msg.substring(0, 300) + "…" : msg);
        }
        return null;
    }

    /**
     * Build a plain-text error reason from the raw (non-JSON or unparseable) HTTP error body.
     * Trims and truncates the body to 300 characters.
     */
    private String buildRawBodyReason(int httpCode, String httpMessage, String errorBody) {
        String trimmed = errorBody.trim();
        return LlmConstants.HTTP_PREFIX + httpCode + " " + httpMessage + ": " +
               (trimmed.length() > 300 ? trimmed.substring(0, 300) + "…" : trimmed);
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Return all models with their current cached status (including error message if DOWN).
     */
    public List<ModelStatus> getAllModelStatuses() {
        return allModels.stream()
                .map(m -> modelStatuses.get(m).get())
                .collect(Collectors.toList());
    }

    /**
     * Return the name of the currently active model.
     */
    public synchronized String getActiveModel() {
        return activeModel.get();
    }

    /**
     * Switch the active model. The model must be in the configured list.
     * When the user manually switches, the chosen model becomes the new primary model
     * and the auto-switched flag is cleared.
     *
     * @param model model name to activate
     * @throws IllegalArgumentException if the model is not in the configured list
     */
    public synchronized void setActiveModel(String model) {
        if (!modelStatuses.containsKey(model)) {
            throw new IllegalArgumentException(
                "Unknown model '" + model + "'. Available: " + allModels);
        }
        String previous = activeModel.getAndSet(model);
        // User explicitly chose this model → it becomes the new primary
        primaryModel.set(model);
        autoSwitched = false;
        log.info("Active LLM model manually switched: {} → {} (new primary)", previous, model);
    }

    /**
     * Return the name of the primary (user-configured) model.
     * This may differ from {@link #getActiveModel()} when the system has auto-switched to a fallback.
     */
    public synchronized String getPrimaryModel() {
        return primaryModel.get();
    }

    /**
     * Return true if the system has automatically switched away from the primary model
     * because it was DOWN. The active model is then a fallback.
     */
    public boolean isAutoSwitched() {
        return autoSwitched;
    }

    /**
     * Set the primary model without necessarily changing the active model.
     * <ul>
     *   <li>If the new primary is currently UP → also switch the active model to it immediately.</li>
     *   <li>If the new primary is DOWN → record it as primary; the adaptive failover will switch
     *       to it automatically once it comes back UP.</li>
     * </ul>
     *
     * @param model model name to designate as primary
     * @throws IllegalArgumentException if the model is not in the configured list
     */
    public synchronized void setPrimaryModel(String model) {
        if (!modelStatuses.containsKey(model)) {
            throw new IllegalArgumentException(
                "Unknown model '" + model + "'. Available: " + allModels);
        }
        String previous = primaryModel.getAndSet(model);
        log.info("Primary LLM model changed: {} → {}", previous, model);

        // If the new primary is UP, switch active to it immediately
        ModelStatus ms = modelStatuses.get(model).get();
        if (ms.status() == LlmStatus.UP) {
            String prevActive = activeModel.getAndSet(model);
            autoSwitched = false;
            log.info("New primary '{}' is UP – also switching active model from '{}'", model, prevActive);
        } else {
            // New primary is DOWN or PENDING – keep current active, mark as auto-switched
            // (the system is now "waiting" for the new primary to come up)
            if (!activeModel.get().equals(model)) {
                autoSwitched = true;
                log.info("New primary '{}' is {} – keeping active model '{}' as fallback",
                    model, ms.status(), activeModel.get());
            }
        }
    }

    /**
     * Return the list of all configured model names.
     */
    public List<String> getAllModels() {
        return allModels;
    }

    /**
     * Compute rolling statistics for a single model.
     * <ul>
     *   <li><b>callsPerMinute</b> — number of calls in the last 60 seconds (true rolling window).</li>
     *   <li><b>successCalls / errorCalls</b> — cumulative all-time counts since startup.</li>
     *   <li><b>avgDurationMs</b> — cumulative mean duration since startup.</li>
     * </ul>
     */
    public ModelStats getModelStats(String model) {
        long[] counts = callCounts.getOrDefault(model, new long[]{0L, 0L});
        long successCalls;
        long errorCalls;
        synchronized (counts) {
            successCalls = counts[0];
            errorCalls   = counts[1];
        }
        long totalCalls = successCalls + errorCalls;

        // calls per minute: count timestamps within the last 60 s
        ConcurrentLinkedDeque<Long> timestamps = callTimestamps.getOrDefault(model, new ConcurrentLinkedDeque<>());
        long nowMs = System.currentTimeMillis();
        long cutoff = nowMs - 60_000L;
        // Prune stale entries (defensive, recordLlmCallMetric already prunes on write)
        while (!timestamps.isEmpty() && timestamps.peekFirst() != null && timestamps.peekFirst() < cutoff) {
            timestamps.pollFirst();
        }
        double callsPerMinute = timestamps.size();

        // average duration
        long[] dur = durationAccum.getOrDefault(model, new long[]{0L, 0L});
        double avgDurationMs;
        synchronized (dur) {
            avgDurationMs = dur[1] > 0 ? (double) dur[0] / dur[1] : 0.0;
        }

        return new ModelStats(totalCalls, successCalls, errorCalls, callsPerMinute, avgDurationMs);
    }

    /**
     * Compute aggregate statistics summed across all configured models.
     */
    public ModelStats getAggregateStats() {
        long totalCalls   = 0;
        long successCalls = 0;
        long errorCalls   = 0;
        double totalCpm   = 0.0;
        long totalDurMs   = 0;
        long totalSamples = 0;

        for (String model : allModels) {
            ModelStats s = getModelStats(model);
            totalCalls   += s.totalCalls();
            successCalls += s.successCalls();
            errorCalls   += s.errorCalls();
            totalCpm     += s.callsPerMinute();

            long[] dur = durationAccum.getOrDefault(model, new long[]{0L, 0L});
            synchronized (dur) {
                totalDurMs   += dur[0];
                totalSamples += dur[1];
            }
        }

        double avgDurationMs = totalSamples > 0 ? (double) totalDurMs / totalSamples : 0.0;
        return new ModelStats(totalCalls, successCalls, errorCalls, totalCpm, avgDurationMs);
    }

    /**
     * Return the cached status of the active model.
     */
    public LlmStatus getCachedStatus() {
        return modelStatuses.get(activeModel.get()).get().status();
    }

    /**
     * Resolve the effective model to use for a flow.
     *
     * <p>Logic:
     * <ol>
     *   <li>If {@code flowModel} is non-null/non-blank AND that model is known AND it is UP
     *       → use the flow-specific model.</li>
     *   <li>If the flow-specific model is DOWN (or unknown) → fall back to the global active model
     *       (which itself may already be a failover from the primary).</li>
     *   <li>If {@code flowModel} is null/blank → use the global active model.</li>
     * </ol>
     *
     * @param flowModel optional model name configured on the flow (may be null or blank)
     * @return the model name that should be used for the LLM call
     */
    public String resolveModelForFlow(String flowModel) {
        if (flowModel == null || flowModel.isBlank()) {
            // No flow-specific override – use global active model
            return activeModel.get();
        }

        AtomicReference<ModelStatus> statusRef = modelStatuses.get(flowModel);
        if (statusRef == null) {
            // Unknown model name – log a warning and fall back to global active
            log.warn("Flow-specific LLM model '{}' is not in the configured model list {}. " +
                     "Falling back to global active model '{}'.", flowModel, allModels, activeModel.get());
            return activeModel.get();
        }

        ModelStatus ms = statusRef.get();
        if (ms.status() == LlmStatus.UP) {
            log.debug("Using flow-specific LLM model '{}'", flowModel);
            return flowModel;
        }

        // Flow-specific model is DOWN or PENDING – fall back to global active model
        String fallback = activeModel.get();
        log.warn("Flow-specific LLM model '{}' is {} – falling back to global active model '{}'",
                flowModel, ms.status(), fallback);
        return fallback;
    }

    /**
     * Send a prompt to the LLM using the currently active model.
     */
    public String sendPrompt(String prompt) {
        return sendPrompt(prompt, null);
    }

    /**
     * Send a prompt to the LLM using the currently active model, with status callbacks.
     */
    public String sendPrompt(String prompt, StatusUpdateCallback statusCallback) {
        return sendPromptWithModel(prompt, activeModel.get(), statusCallback);
    }

    /**
     * Send a prompt to the LLM using a specific model.
     * Records Golden Signal metrics (TELEMETRY_STANDARDS.md §"AI/ML Components"):
     * {@code llm_calls_total}, {@code llm_call_duration_seconds},
     * {@code llm_tokens_input_total}, {@code llm_tokens_generated_total}.
     * Wraps the call in a manual span with W3C trace context injection.
     */
    public String sendPromptWithModel(String prompt, String model, StatusUpdateCallback statusCallback) {
        if (!modelStatuses.containsKey(model)) {
            throw new IllegalArgumentException("Unknown model: " + model);
        }

        Span span = buildLlmSpan(model);
        try (Scope ignored = span == null ? null : span.makeCurrent()) {
            return executeWithRetries(prompt, model, statusCallback, span);
        } catch (Exception e) {
            markLlmSpanFailure(span, e);
            throw e;
        } finally {
            if (span != null) span.end();
        }
    }

    private Span buildLlmSpan(String model) {
        if (llmTracer == null) return null;
        return llmTracer.spanBuilder("llm.call")
                .setAttribute("orbit.llm.model", model)
                .startSpan();
    }

    private void markLlmSpanFailure(Span span, Exception e) {
        if (span == null) return;
        span.recordException(e);
        String status = isTimeout(e) ? LlmConstants.STATUS_TIMEOUT : LlmConstants.STATUS_ERROR;
        span.setAttribute("orbit.llm.status", status);
        span.setStatus(StatusCode.ERROR, e.getMessage());
    }

    private boolean isTimeout(Exception e) {
        Throwable t = e;
        while (t != null) {
            if (t instanceof SocketTimeoutException) return true;
            t = t.getCause();
        }
        return false;
    }

    private String executeWithRetries(String prompt, String model, StatusUpdateCallback statusCallback, Span span) {
        AtomicReference<Exception> lastException = new AtomicReference<>(null);
        long callStartMs = System.currentTimeMillis();
        int timeouts = 0;
        int attemptsMade = 0;

        for (int attempt = 1; attempt <= maxRetries; attempt++) {
            attemptsMade = attempt;
            if (span != null) span.setAttribute("orbit.llm.attempt", (long) attempt);
            try {
                log.debug("Sending request to LLM model {} (attempt {}/{})", model, attempt, maxRetries);

                String requestBody = buildRequestBody(prompt, model);
                log.debug("LLM request to {} body size: {} chars", apiUrl, requestBody.length());

                Request request = buildAuthenticatedRequest(requestBody);

                String result = executeWithResponse(request, model, attempt, statusCallback,
                        lastException, callStartMs, prompt.length());
                if (result != null) {
                    if (span != null) {
                        span.setAttribute("orbit.llm.status", LlmConstants.STATUS_SUCCESS);
                        span.setAttribute("orbit.llm.tokens.input", (long) Math.max(1, prompt.length() / 4));
                        span.setAttribute("orbit.llm.tokens.output", (long) Math.max(1, result.length() / 4));
                    }
                    return result;
                }
            } catch (SocketTimeoutException e) {
                lastException.set(e);
                timeouts++;
                boolean willRetry = attempt < maxRetries && timeouts <= maxTimeoutRetries;
                handleSocketTimeout(e, model, attempt, willRetry, statusCallback, callStartMs, prompt.length());
                if (!willRetry) break;
            } catch (IOException e) {
                lastException.set(e);
                handleIoException(e, model, attempt, statusCallback, callStartMs, prompt.length());
            } catch (Exception e) {
                log.error("Unexpected error communicating with LLM", e);
                recordLlmCallMetric(model, LlmConstants.STATUS_ERROR, callStartMs, prompt.length(), 0);
                throw new RuntimeException("Failed to communicate with LLM", e);
            }
        }

        log.error("Failed to communicate with LLM after {} attempts", attemptsMade);
        recordLlmCallMetric(model, LlmConstants.STATUS_ERROR, callStartMs, prompt.length(), 0);
        throw new RuntimeException("Failed to communicate with LLM after " + attemptsMade + " attempts",
                lastException.get());
    }

    private Request buildAuthenticatedRequest(String requestBody) {
        Request.Builder requestBuilder = new Request.Builder()
                .url(apiUrl)
                .post(RequestBody.create(requestBody, MediaType.parse(MEDIA_TYPE_JSON)));

        if (apiKey != null && !apiKey.isEmpty()) {
            requestBuilder.addHeader("Authorization", AUTH_BEARER + apiKey);
        }

        if (textMapPropagator != null) {
            textMapPropagator.inject(Context.current(), requestBuilder, TRACE_SETTER);
        } else if (openTelemetry != null) {
            io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator.getInstance()
                    .inject(Context.current(), requestBuilder, TRACE_SETTER);
        }

        return requestBuilder.build();
    }

    private String executeWithResponse(Request request, String model, int attempt,
                                       StatusUpdateCallback statusCallback,
                                       AtomicReference<Exception> lastExceptionRef,
                                       long callStartMs, int promptLength) throws IOException {
        try (Response response = clientForModel(model).newCall(request).execute()) {
            if (!response.isSuccessful()) {
                handleErrorResponse(response, model, attempt,
                        statusCallback, lastExceptionRef, callStartMs, promptLength);
                return null;
            }
            return handleSuccessResponse(response, model, attempt,
                    statusCallback, callStartMs, promptLength);
        }
    }

    private boolean handleErrorResponse(Response response, String model, int attempt,
                                        StatusUpdateCallback statusCallback,
                                        AtomicReference<Exception> lastExceptionRef,
                                        long callStartMs, int promptLength) throws IOException {
        String errorBody = "";
        try {
            ResponseBody body = response.body();
            if (body != null) {
                errorBody = body.string();
            }
        } catch (IOException ignored) {
            log.debug("Could not read LLM error response body: {}", ignored.getMessage());
        }

        String errorMsg = String.format("LLM API error %d: %s", response.code(), response.message());
        log.warn("LLM API returned {} for model {}: body={}", response.code(), model,
                errorBody.length() > 500 ? errorBody.substring(0, 500) : errorBody);

        if (statusCallback != null) {
            statusCallback.updateStatus(errorMsg);
        }

        if (response.code() >= 500 && response.code() < 600 && attempt < maxRetries) {
            log.warn("LLM API returned server error {} (attempt {}/{}), will retry",
                response.code(), attempt, maxRetries);
            lastExceptionRef.set(new IOException("Server error: " + response.code() + " - " + response.message()));
            if (statusCallback != null) {
                statusCallback.updateStatus(String.format(
                    "LLM server error %d (attempt %d/%d), retrying after %dms...",
                    response.code(), attempt, maxRetries, getRetryDelay(attempt)));
            }
            waitBeforeRetry(attempt);
            return true;
        }

        recordLlmCallMetric(model, LlmConstants.STATUS_ERROR, callStartMs, promptLength, 0);
        throw new IOException("Unexpected response code: " + response.code() +
                            " - " + response.message() +
                            (errorBody.isBlank() ? "" : " | " + errorBody.substring(0, Math.min(300, errorBody.length()))));
    }

    private String handleSuccessResponse(Response response, String model, int attempt,
                                         StatusUpdateCallback statusCallback,
                                         long callStartMs, int promptLength) throws IOException {
        if (statusCallback != null) {
            statusCallback.updateStatus(String.format("LLM API call successful (HTTP %d)", response.code()));
        }

        // OkHttp 5: Response.body() is non-null for responses returned by execute()/newCall
        String responseBody = response.body().string();
        String content = parseResponse(responseBody);

        if (attempt > 1) {
            log.info("LLM request succeeded on attempt {}/{}", attempt, maxRetries);
        }
        log.debug("LLM response: {}", content);

        recordLlmCallMetric(model, LlmConstants.STATUS_SUCCESS, callStartMs, promptLength, content.length());

        return content;
    }

    private void handleSocketTimeout(SocketTimeoutException e, String model, int attempt,
                                    boolean willRetry,
                                    StatusUpdateCallback statusCallback,
                                    long callStartMs, int promptLength) {
        if (willRetry) {
            log.warn("Socket timeout on attempt {}/{}: {}, will retry after {}ms",
                attempt, maxRetries, e.getMessage(), getRetryDelay(attempt));
            if (statusCallback != null) {
                statusCallback.updateStatus(String.format(
                    "LLM timeout (attempt %d/%d), retrying after %dms...",
                    attempt, maxRetries, getRetryDelay(attempt)));
            }
            waitBeforeRetry(attempt);
        } else {
            log.error("Socket timeout after {} attempt(s) (model {}, timeout {}ms): {}",
                attempt, model, getTimeoutMs(model), e.getMessage());
            recordLlmCallMetric(model, LlmConstants.STATUS_TIMEOUT, callStartMs, promptLength, 0);
        }
    }

    private void handleIoException(IOException e, String model, int attempt,
                                   StatusUpdateCallback statusCallback,
                                   long callStartMs, int promptLength) {
        if (isRetryableNetworkError(e) && attempt < maxRetries) {
            log.warn("Network error (attempt {}/{}): {}, will retry after {}ms",
                attempt, maxRetries, e.getMessage(), getRetryDelay(attempt));
            if (statusCallback != null) {
                statusCallback.updateStatus(String.format(
                    "Network error (attempt %d/%d): %s, retrying after %dms...",
                    attempt, maxRetries, e.getMessage(), getRetryDelay(attempt)));
            }
            waitBeforeRetry(attempt);
        } else {
            log.error("Non-retryable error or max retries reached", e);
            recordLlmCallMetric(model, LlmConstants.STATUS_ERROR, callStartMs, promptLength, 0);
            throw new RuntimeException("Failed to communicate with LLM: " + e.getMessage(), e);
        }
    }

    /**
     * Record LLM call metrics following TELEMETRY_STANDARDS.md §"AI/ML Components".
     * Token counts are estimated: ~4 chars per token (standard approximation).
     * Also updates the in-memory rolling stats accumulators for the home-screen dashboard.
     */
    private void recordLlmCallMetric(String model, String status, long startMs, int inputChars, int outputChars) {
        long nowMs = System.currentTimeMillis();
        long durationMs = nowMs - startMs;

        // ── In-memory rolling stats (always recorded, no dependency on MetricsConfig) ──
        // 1. Rolling 60-s timestamp window for calls-per-minute
        ConcurrentLinkedDeque<Long> timestamps = callTimestamps.get(model);
        if (timestamps != null) {
            timestamps.addLast(nowMs);
            // Prune entries older than 60 seconds
            long cutoff = nowMs - 60_000L;
            while (!timestamps.isEmpty() && timestamps.peekFirst() < cutoff) {
                timestamps.pollFirst();
            }
        }

        // 2. Cumulative success/error counts
        long[] counts = callCounts.get(model);
        if (counts != null) {
            boolean success = LlmConstants.TAG_SUCCESS.equals(status);
            synchronized (counts) {
                if (success) counts[0]++;
                else         counts[1]++;
            }
        }

        // 3. Duration accumulator for average
        long[] dur = durationAccum.get(model);
        if (dur != null) {
            synchronized (dur) {
                dur[0] += durationMs;
                dur[1]++;
            }
        }

        // ── Micrometer metrics (optional – may be null in tests) ──────────────────
        if (metricsConfig == null) return;
        try {
            metricsConfig.llmCallsCounter(model, status).increment();
            metricsConfig.llmCallTimer(model).record(durationMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            // Estimate tokens: ~4 chars per token
            if (inputChars > 0) {
                metricsConfig.llmTokensInputCounter(model).increment(Math.max(1, inputChars / 4));
            }
            if (outputChars > 0) {
                metricsConfig.llmTokensGeneratedCounter(model).increment(Math.max(1, outputChars / 4));
            }
        } catch (Exception e) {
            log.debug("Failed to record LLM metrics: {}", e.getMessage());
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private List<String> parseModels(String raw) {
        if (raw == null || raw.isBlank()) return Collections.emptyList();
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    private boolean isRetryableNetworkError(IOException e) {
        String message = e.getMessage();
        if (message == null) return false;
        message = message.toLowerCase();
        return message.contains("timeout") ||
               message.contains("connection reset") ||
               message.contains("connection refused") ||
               message.contains("broken pipe") ||
               message.contains("socket closed");
    }

    private long getRetryDelay(int attempt) {
        return retryDelayMs * (long) Math.pow(2, attempt - 1.0);
    }

    private void waitBeforeRetry(int attempt) {
        try {
            Thread.sleep(getRetryDelay(attempt));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            log.warn("Retry wait interrupted");
            throw new RuntimeException("Retry wait was interrupted", ie);
        }
    }

    private String buildRequestBody(String prompt, String modelName) throws IOException {
        // Build the request body using Jackson to ensure proper JSON escaping
        com.fasterxml.jackson.databind.node.ObjectNode root = objectMapper.createObjectNode();
        root.put(LlmConstants.FIELD_MODEL, modelName);
        root.put(LlmConstants.FIELD_TEMPERATURE, 0.1);
        root.put(LlmConstants.FIELD_STREAM, false);
        // Note: do NOT add max_tokens here – LiteLLM proxy may reject it for some models.
        // The proxy enforces its own limits per model configuration.

        com.fasterxml.jackson.databind.node.ArrayNode messages = root.putArray(LlmConstants.FIELD_MESSAGES);
        com.fasterxml.jackson.databind.node.ObjectNode userMsg = messages.addObject();
        userMsg.put(LlmConstants.FIELD_ROLE, LlmConstants.ROLE_USER);
        userMsg.put(LlmConstants.FIELD_CONTENT, prompt);

        String body = objectMapper.writeValueAsString(root);
        log.info("LLM request to {} – model: {}, body size: {} chars, prompt size: {} chars",
                apiUrl, modelName, body.length(), prompt.length());
        return body;
    }

    // ── TLS / SSL helpers ─────────────────────────────────────────────────────

    /**
     * Build an OkHttpClient.Builder trusting the JVM default CAs plus any extra CA
     * certificates configured via {@code orbit.tls.ca-cert-path} / {@code ORBIT_TLS_CA_CERT_PATH}.
     */
    private static OkHttpClient.Builder okHttpBuilder() {
        List<X509Certificate> extra = TlsSupport.loadConfiguredCertificates();
        if (extra.isEmpty()) {
            return new OkHttpClient.Builder();
        }
        X509TrustManager tm = TlsSupport.trustManager(extra);
        return new OkHttpClient.Builder()
                .sslSocketFactory(TlsSupport.sslContext(tm).getSocketFactory(), tm);
    }

    private String parseResponse(String responseBody) throws IOException {
        JsonNode root = objectMapper.readTree(responseBody);

        if (root.has(LlmConstants.FIELD_CHOICES) && root.get(LlmConstants.FIELD_CHOICES).isArray() && root.get(LlmConstants.FIELD_CHOICES).size() > 0) {
            JsonNode firstChoice = root.get(LlmConstants.FIELD_CHOICES).get(0);
            if (firstChoice.has(LlmConstants.FIELD_MESSAGE) && firstChoice.get(LlmConstants.FIELD_MESSAGE).has(LlmConstants.FIELD_CONTENT)) {
                return firstChoice.get(LlmConstants.FIELD_MESSAGE).get(LlmConstants.FIELD_CONTENT).asText();
            }
        }

        if (root.has(LlmConstants.FIELD_CONTENT)) {
            return root.get(LlmConstants.FIELD_CONTENT).asText();
        }

        log.warn("Unexpected response format, returning full body");
        return responseBody;
    }
}
