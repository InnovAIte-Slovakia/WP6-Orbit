// Generated/modified by AI opencode, used model google/claude-sonnet-4-6
package sk.innovaite.orbit.agents;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import sk.innovaite.orbit.config.AgentFlowProperties;
import sk.innovaite.orbit.config.MetricsConfig;
import sk.innovaite.orbit.config.MonitoringProperties;
import sk.innovaite.orbit.monitoring.MonitoringEntry;
import sk.innovaite.orbit.monitoring.TempoJsonFilter;
import sk.innovaite.orbit.service.LlmService;

import org.mozilla.javascript.Context;
import org.mozilla.javascript.NativeArray;
import org.mozilla.javascript.NativeObject;
import org.mozilla.javascript.Scriptable;
import sk.innovaite.orbit.repository.db.LlmLogRepository;
import org.mozilla.javascript.ScriptableObject;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Core service that manages agent flow execution.
 *
 * <p>On startup each enabled flow gets its own scheduled task that:
 * <ol>
 *   <li>Fetches data from the configured source (Loki logs or Prometheus metrics)
 *       for the window [lastExecuted, now].</li>
 *   <li>If no data is found the window is kept (lastExecuted is NOT advanced) and
 *       the cycle is skipped silently – the next cycle will query a wider range
 *       [lastExecuted, now+interval] until data appears.</li>
 *   <li>Depending on flowType:
 *       <ul>
 *         <li>LLM: builds an LLM prompt with the log/metric content and sends it to the LLM.</li>
 *         <li>REGEX: applies regex patterns directly to log lines (no LLM call).</li>
 *         <li>CONDITION: evaluates AND/OR metric threshold conditions (no LLM call).</li>
 *       </ul>
 *   </li>
 *   <li>Stores the {@link FlowExecution} result in an in-memory ring-buffer.</li>
 *   <li>Notifies registered listeners (SSE emitters) of the new result.</li>
 *   <li>Reports findings to Loki via {@link AgentFlowLokiReporter} when anomalies are found.</li>
 * </ol>
 *
 * <p>There is no database – the last-executed timestamp is kept in memory and resets
 * to app-start time on restart (or reload).
 *
 * <p>Supports runtime reload via {@link #reload(AgentFlowProperties)} which cancels
 * all running tasks and restarts with the new configuration.
 *
 * <p><b>Adaptive window sizing:</b> When the LLM returns a context-window-exceeded error
 * (HTTP 400 with ContextWindowExceededError), the effective window is halved and the
 * same time period is retried with smaller sub-windows until it succeeds. After a
 * configurable number of consecutive successes the window is gradually restored toward
 * the configured maximum.
 */
@Slf4j
@Service
public class AgentFlowService {

    private static final DateTimeFormatter ISO_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    /** Maximum number of executions kept per flow. */
    private static final int MAX_EXECUTIONS_PER_FLOW = 50;

    /**
     * Minimum effective window in seconds (30 s).
     * Below this we cannot shrink further – the window is just too busy.
     */
    private static final long MIN_WINDOW_SECONDS = 30L;

    /**
     * Number of consecutive successful LLM calls before the effective window
     * is expanded by one step back toward the configured maximum.
     */
    private static final int SUCCESSES_BEFORE_EXPAND = 3;

    /**
     * Maximum characters per individual log message line.
     * Long stack-traces / error blobs are truncated to this length to prevent
     * a single log entry from blowing up the LLM context window.
     */
    private static final int MAX_CHARS_PER_LOG_LINE = 500;

    /**
     * Maximum total characters for the log content block sent to the LLM.
     * Gemma4-31b has 262 144 token limit; at ~4 chars/token that is ~1 M chars.
     * We stay well below that to leave room for the prompt template.
     * ~200 000 chars ≈ 50 000 tokens – a safe budget.
     */
    private static final int MAX_TOTAL_LOG_CHARS = 200_000;

    /** Status string returned by JS scripts indicating anomalies were found. */
    private static final String STATUS_ANOMALIES_FOUND = "anomalies_found";

    // ── Default Values for JS/JSON Processing ─────────────────────────────────
    private static final String DEFAULT_SEVERITY = "medium";
    private static final String DEFAULT_STATUS_OK = "ok";

    // ── Default Values ─────────────────────────────────────────────────────────
    private static final String DEFAULT_LOKI_SEVERITY = "warn";

    /** Parameter object for window execution context. */
    private record WindowContext(
            String execId,
            Instant executedAt,
            String windowFrom,
            String windowTo,
            long effectiveWindowSeconds,
            Instant windowEnd) {}
    private static final String DEFAULT_DATA_SOURCE = "LOKI";
    private static final String DEFAULT_FLOW_TYPE = "LLM";

    // ── Window Result Values ───────────────────────────────────────────────────
    private static final String WINDOW_RESULT_TROUBLED = "troubled";
    private static final String WINDOW_RESULT_NOISY    = "noisy";
    private static final String WINDOW_RESULT_CLEAN    = "clean";

    // ── Judgment Result Values ─────────────────────────────────────────────────
    private static final String JUDGMENT_OK      = "OK";
    private static final String JUDGMENT_FAILURE = "FAILURE";

    // ── JS/JSON result map keys ────────────────────────────────────────────────
    private static final String KEY_STATUS      = "status";
    private static final String KEY_SUMMARY     = "summary";
    private static final String KEY_FINDINGS    = "findings";
    private static final String KEY_SEVERITY    = "severity";
    private static final String KEY_EVIDENCE    = "evidence";
    private static final String KEY_DESCRIPTION = "description";
    private static final String KEY_ERROR       = "error";
    private static final String KEY_SIMILARITY  = "similarity_percentage";
    private static final String KEY_JUDGMENT    = "judgment";
    private static final String KEY_RAW_OUTPUT  = "rawOutput";

    // ── Span / trace string constants ─────────────────────────────────────────
    private static final String UNKNOWN         = "unknown";
    private static final String SPAN_ID_PREFIX  = " spanId=";
    /**
     * Sentinel returned by {@link #buildTraceContent} when every span was filtered out
     * by the configured {@code tempo-json-filter} (or no spans had any JSON content).
     * When the LLM flow detects this sentinel it short-circuits with {@code NO_LOGS}
     * instead of calling the LLM and risking a false-positive anomaly classification.
     */
    private static final String NO_SPAN_CONTENT_SENTINEL = "(no span content available)";

    // ── JavaScript evaluation prefix ──────────────────────────────────────────
    private static final String JS_JSON_PARSE   = "JSON.parse(";
    private static final String JS_IIFE_PREFIX  = "(function() {\n";
    private static final String JS_IIFE_SUFFIX  = "\n})()";

    /** Rhino/JavaScript undefined value as a string. */
    private static final String JS_UNDEFINED = "undefined";

    // ── Error message prefixes ─────────────────────────────────────────────────
    private static final String EVAL_ERROR_PREFIX = "Evaluation error: ";
    private static final String ERROR_PREFIX      = "ERROR: ";

    private final ObservabilityClients observability;
    private final LlmService llmService;
    private final AgentFlowLokiReporter lokiReporter;
    private final LogSourceRegistry logSourceRegistry;
    private final MonitoringProperties monitoringProperties;
    private final MetricConditionEvaluator conditionEvaluator;
    private final LlmLogRepository llmLogRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Metrics — injected after construction (avoids circular dep with MetricsConfig). */
    @Autowired(required = false)
    private MetricsConfig metricsConfig;

    /** OTel tracer for agent flow spans (TELEMETRY_STANDARDS.md §"Tracing Standards"). */
    @Autowired(required = false)
    private OpenTelemetry openTelemetry;

    /** Composite version string "bl-<backend-tag>_ui-<frontend-tag>" set by Helm via OTEL_SERVICE_VERSION. */
    @Value("${orbit.telemetry.service-version:bl-local_ui-local}")
    private String serviceVersion;

    /** Tracer obtained from openTelemetry in @PostConstruct; null when OTel bean is absent. */
    private Tracer flowTracer;

    /** Current active properties (may be replaced on reload). */
    private final AtomicReference<AgentFlowProperties> props;

    /** Per-flow ring-buffer of recent executions (survives reload). */
    private final Map<String, Deque<FlowExecution>> executionHistory = new ConcurrentHashMap<>();

    /** Per-flow last-executed timestamp (starts at app-start time; reset on reload). */
    private final Map<String, AtomicReference<Instant>> lastExecuted = new ConcurrentHashMap<>();

    /**
     * Per-flow effective window size in seconds.
     * Starts at the configured windowMinutes * 60, shrinks on context-window errors,
     * grows back on consecutive successes.
     */
    private final Map<String, AtomicLong> effectiveWindowSeconds = new ConcurrentHashMap<>();

    /**
     * Per-flow consecutive-success counter used to decide when to expand the window.
     */
    private final Map<String, AtomicLong> consecutiveSuccesses = new ConcurrentHashMap<>();

    /** Active scheduled futures – cancelled on reload. */
    private final List<ScheduledFuture<?>> activeFutures = new CopyOnWriteArrayList<>();

    /** Per-flow scheduled future – used to compute next execution time. */
    private final Map<String, ScheduledFuture<?>> flowFutures = new ConcurrentHashMap<>();

    /** Registered SSE listeners – notified on each new execution. */
    private final List<FlowExecutionListener> listeners = new CopyOnWriteArrayList<>();

    // ── CONDITION flow alert suppression ──────────────────────────────────────

    /**
     * Per-flow timestamp of the last Loki push for a CONDITION flow.
     * Used together with {@link #conditionLastAlertFingerprint} to suppress repeated
     * pushes for the same persistent fault within the configured cooldown window.
     * Reset on {@link #reload(AgentFlowProperties)}.
     */
    private final Map<String, Instant> conditionLastAlertedAt = new ConcurrentHashMap<>();

    /**
     * Per-flow fingerprint of the last CONDITION alert that was pushed to Loki.
     * The fingerprint is a hash of the sorted identities of the fired series
     * (metric name + labels + threshold), representing "which series are currently
     * firing which condition". Live metric values are deliberately excluded so that a
     * persistent fault whose value merely fluctuates keeps a stable fingerprint.
     * A fingerprint change means the alert state changed → push immediately regardless of cooldown.
     * Cleared when the flow returns to OK so the next HIT always alerts.
     * Reset on {@link #reload(AgentFlowProperties)}.
     */
    private final Map<String, Integer> conditionLastAlertFingerprint = new ConcurrentHashMap<>();

    // ── Per-flow rolling Loki-entry stats ──────────────────────────────────────

    /**
     * Per-flow rolling 60-second window of Loki-push timestamps (ANOMALIES_FOUND only).
     * Used to compute Loki entries / minute for the home-screen dashboard.
     */
    private final Map<String, ConcurrentLinkedDeque<Long>> lokiTimestamps = new ConcurrentHashMap<>();

    /**
     * Immutable snapshot of per-flow statistics for the home-screen dashboard.
     */
    public record FlowStats(
        String flowName,
        String flowType,
        String source,
        long totalExecutions,
        long okCount,
        long anomaliesFoundCount,
        long errorCount,
        long noLogsCount,
        long lokiEntriesTotal,          // cumulative ANOMALIES_FOUND count since startup
        double lokiEntriesPerMinute,    // rolling 60-second rate
        long lastExecutedAtMillis,      // epoch-ms of the most recent execution (0 = none yet)
        long lastAnomalyAtMillis,       // epoch-ms of the most recent ANOMALIES_FOUND (0 = none)
        String color                    // hex color from agents.yml (null = not configured)
    ) {}

    /**
     * Cumulative per-flow counters: [ok, anomaliesFound, error, noLogs, lokiTotal].
     * Index constants below.
     */
    private static final int IDX_OK = 0;
    private static final int IDX_ANOMALY = 1;
    private static final int IDX_ERROR = 2;
    private static final int IDX_NOLOGS = 3;
    private static final int IDX_LOKI = 4;
    private final Map<String, long[]> flowCounters = new ConcurrentHashMap<>();

    private final ScheduledExecutorService scheduler =
            Executors.newScheduledThreadPool(8, r -> {
                Thread t = new Thread(r, "agent-flow-scheduler");
                t.setDaemon(true);
                return t;
            });

    private final ThreadPoolExecutor llmExecutor =
            new ThreadPoolExecutor(
                    4,
                    16,
                    60L, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(256),
                    r -> {
                        Thread t = new Thread(r, "agent-flow-llm");
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.CallerRunsPolicy());

    /** Max wall-clock time of one user JS script (ms). */
    @Value("${agents.js-sandbox.timeout-ms:5000}")
    private long jsScriptTimeoutMs = JsScriptSandbox.DEFAULT_TIMEOUT_MS;

    /** Worker threads of the dedicated JS script pool (separate from llmExecutor). */
    @Value("${agents.js-sandbox.pool-size:4}")
    private int jsScriptPoolSize = JsScriptSandbox.DEFAULT_POOL_SIZE;

    /** Queue capacity of the dedicated JS script pool. */
    @Value("${agents.js-sandbox.queue-size:8}")
    private int jsScriptQueueSize = JsScriptSandbox.DEFAULT_QUEUE_SIZE;

    /** Sandbox (deny-by-default, time-limited, own thread pool) for user-provided JS. */
    private volatile JsScriptSandbox jsSandbox;

    private JsScriptSandbox jsSandbox() {
        JsScriptSandbox sb = jsSandbox;
        if (sb == null) {
            synchronized (this) {
                sb = jsSandbox;
                if (sb == null) {
                    sb = new JsScriptSandbox(jsScriptTimeoutMs, jsScriptPoolSize, jsScriptQueueSize);
                    jsSandbox = sb;
                }
            }
        }
        return sb;
    }

    /** Immutable context passed through the flow-type dispatch chain. */
    private record FlowExecutionContext(
            String execId,
            Instant executedAt,
            String windowFromStr,
            String windowToStr,
            List<MonitoringEntry> data,
            long effWindowSec,
            ExclusionResult exclusionResult) {}

    /**
     * Result of applying log-exclusion rules to the raw Loki data set.
     *
     * @param filteredData              data after excluded lines have been removed
     * @param excludedCount             number of lines that were removed
     * @param matchedRuleDescriptions   human-readable description of each fired rule
     */
    private record ExclusionResult(
            List<MonitoringEntry> filteredData,
            int excludedCount,
            List<String> matchedRuleDescriptions) {

        /** Sentinel value used when no exclusion rules are configured or none matched. */
        static final ExclusionResult NONE = new ExclusionResult(List.of(), 0, List.of());
    }

    /** Functional interface for SSE push notifications. */
    @FunctionalInterface
    public interface FlowExecutionListener {
        void onExecution(FlowExecution execution);
    }

    public AgentFlowService(
            AgentFlowProperties props,
            ObservabilityClients observability,
            LlmService llmService,
            LlmLogRepository llmLogRepository,
            AgentFlowLokiReporter lokiReporter,
            LogSourceRegistry logSourceRegistry,
            MetricConditionEvaluator conditionEvaluator,
            MonitoringProperties monitoringProperties) {
        this.props = new AtomicReference<>(props);
        this.observability = observability;
        this.llmService = llmService;
        this.lokiReporter = lokiReporter;
        this.logSourceRegistry = logSourceRegistry;
        this.monitoringProperties = monitoringProperties;
        this.conditionEvaluator = conditionEvaluator;
        this.llmLogRepository = llmLogRepository;
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    @PostConstruct
    public void startFlows() {
        // Initialise OTel tracer (TELEMETRY_STANDARDS.md §"Manual Instrumentation")
        if (openTelemetry != null) {
            flowTracer = openTelemetry.getTracer("orbit-agent", serviceVersion);
        }
        if (metricsConfig != null) {
            if (scheduler instanceof ThreadPoolExecutor schedulerPool) {
                metricsConfig.registerExecutorGauges(schedulerPool, "scheduler");
            }
            metricsConfig.registerExecutorGauges(llmExecutor, "llm");
        }
        startFlowsInternal(props.get(), Instant.now());
    }

    @PreDestroy
    public void shutdown() {
        cancelAllFutures();
        scheduler.shutdownNow();
        llmExecutor.shutdownNow();
        if (jsSandbox != null) {
            jsSandbox.shutdown();
        }
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Reload flows with a new configuration.
     * Cancels all running tasks, resets timestamps, and starts fresh.
     *
     * @param newProps the new configuration to apply
     */
    public synchronized void reload(AgentFlowProperties newProps) {
        log.info("Reloading agent flows with {} flows", newProps.getFlows().size());
        cancelAllFutures();
        this.props.set(newProps);
        // Reset timestamps and adaptive state so flows start from now
        lastExecuted.clear();
        effectiveWindowSeconds.clear();
        consecutiveSuccesses.clear();
        flowFutures.clear();
        conditionLastAlertedAt.clear();
        conditionLastAlertFingerprint.clear();
        startFlowsInternal(newProps, Instant.now());
        log.info("Agent flows reloaded successfully");
    }

    /** Return all recent executions across all flows, newest first. */
    public List<FlowExecution> getAllExecutions() {
        return executionHistory.values().stream()
                .flatMap(Deque::stream)
                .sorted(Comparator.comparingLong(FlowExecution::getExecutedAtMillis).reversed())
                .collect(Collectors.toList());
    }

    /** Return recent executions for a specific flow, newest first. */
    public List<FlowExecution> getExecutionsForFlow(String flowName) {
        Deque<FlowExecution> deque = executionHistory.get(flowName);
        if (deque == null) return Collections.emptyList();
        List<FlowExecution> list = new ArrayList<>(deque);
        list.sort(Comparator.comparingLong(FlowExecution::getExecutedAtMillis).reversed());
        return list;
    }

    /** Return the names of all configured (and enabled) flows. */
    public List<String> getFlowNames() {
        return props.get().getFlows().stream()
                .filter(AgentFlowProperties.FlowConfig::isEnabled)
                .map(AgentFlowProperties.FlowConfig::getName)
                .collect(Collectors.toList());
    }

    /**
     * Return a map of flow name → next scheduled execution time in epoch millis.
     * Uses the remaining delay reported by the {@link ScheduledFuture} for each flow.
     * If a flow has no future (e.g. disabled), it is omitted from the result.
     */
    public Map<String, Long> getFlowSchedule() {
        Map<String, Long> schedule = new LinkedHashMap<>();
        long nowMs = System.currentTimeMillis();
        for (Map.Entry<String, ScheduledFuture<?>> entry : flowFutures.entrySet()) {
            ScheduledFuture<?> future = entry.getValue();
            if (future != null && !future.isCancelled() && !future.isDone()) {
                long delayMs = future.getDelay(TimeUnit.MILLISECONDS);
                schedule.put(entry.getKey(), nowMs + delayMs);
            }
        }
        return schedule;
    }

    /** Return the current active properties. */
    public AgentFlowProperties getProps() {
        return props.get();
    }

    /**
     * Return the in-memory environment health summary.
     *
     * <p>Delegates to {@link LogSourceRegistry#buildSummary()} which aggregates
     * the health of each distinct log-producing service/project observed by the
     * agent flows. No database is used – all state is in-memory.
     */
    public EnvironmentHealthSummary getEnvironmentSummary() {
        return logSourceRegistry.buildSummary();
    }

    /** Register a listener to be notified on each new execution. */
    public void addListener(FlowExecutionListener listener) {
        listeners.add(listener);
    }

    /** Remove a previously registered listener. */
    public void removeListener(FlowExecutionListener listener) {
        listeners.remove(listener);
    }

    /**
     * Trigger an immediate (out-of-schedule) execution of the named flow.
     *
     * <p>Resets {@code lastExecuted} for the flow to {@code now - windowSize} so that
     * the window is immediately "ready" regardless of where the scheduler currently is.
     * The flow is then run asynchronously on the shared scheduler thread pool so this
     * method returns immediately. The result will be pushed to SSE listeners as usual.
     *
     * @param flowName the name of the flow to execute
     * @throws IllegalArgumentException if no enabled flow with that name exists
     */
    public void executeNow(String flowName) {
        AgentFlowProperties.FlowConfig flow = props.get().getFlows().stream()
                .filter(f -> f.getName().equals(flowName) && f.isEnabled())
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException(
                        "No enabled flow found with name: " + flowName));

        // Reset the window so runFlow sees a window that ends at "now" and is not skipped.
        long windowSec = effectiveWindowSeconds
                .getOrDefault(flowName, new AtomicLong(flow.getWindowMinutes() * 60L))
                .get();
        Instant newWindowStart = Instant.now().minusSeconds(windowSec);
        AtomicReference<Instant> ref = lastExecuted.get(flowName);
        if (ref != null) {
            ref.set(newWindowStart);
        } else {
            lastExecuted.put(flowName, new AtomicReference<>(newWindowStart));
        }

        log.info("Manual 'execute now' triggered for flow '{}' (window reset to {} → now)", flowName, newWindowStart);
        scheduler.submit(() -> runFlow(flow));
    }

    // ── Internal flow management ──────────────────────────────────────────────

    private void startFlowsInternal(AgentFlowProperties flowProps, Instant startTime) {
        if (!flowProps.isEnabled()) {
            log.info("Agent flows are disabled (agents.enabled=false)");
            return;
        }

        int stagger = 0;
        for (AgentFlowProperties.FlowConfig flow : flowProps.getFlows()) {
            if (!flow.isEnabled()) {
                log.info("Flow '{}' is disabled – skipping", flow.getName());
                continue;
            }

            executionHistory.computeIfAbsent(flow.getName(), k -> new ArrayDeque<>());
            // Initialise rolling stats accumulators (survive reload)
            lokiTimestamps.computeIfAbsent(flow.getName(), k -> new ConcurrentLinkedDeque<>());
            flowCounters.computeIfAbsent(flow.getName(), k -> new long[5]);

            long configuredWindowSeconds = flow.getWindowMinutes() * 60L;

            // Initialise adaptive state (only if not already present – survives reload for history)
            effectiveWindowSeconds.computeIfAbsent(flow.getName(),
                    k -> new AtomicLong(configuredWindowSeconds));
            consecutiveSuccesses.computeIfAbsent(flow.getName(), k -> new AtomicLong(0));

            // Start the window BEFORE app start so the first execution fires immediately.
            // windowStart = now - windowMinutes → windowEnd = now (already in the past).
            Instant firstWindowStart = startTime.minusSeconds(configuredWindowSeconds);
            lastExecuted.computeIfAbsent(flow.getName(), k -> new AtomicReference<>(firstWindowStart));

            long intervalMs = flow.getIntervalSeconds() * 1000L;
            // Stagger initial delay: 3s, 5s, 7s, ... so flows don't all fire at once
            long initialDelayMs = 3000L + (stagger++ * 2000L);

            ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(
                    () -> runFlow(flow),
                    initialDelayMs,
                    intervalMs,
                    TimeUnit.MILLISECONDS);

            activeFutures.add(future);
            flowFutures.put(flow.getName(), future);

            log.info("Scheduled flow '{}' [{}→{}] every {}s (window={}min, first window: {} → {})",
                    flow.getName(),
                    flow.getSource() != null ? flow.getSource().name() : DEFAULT_DATA_SOURCE,
                    flow.getFlowType() != null ? flow.getFlowType().name() : DEFAULT_FLOW_TYPE,
                    flow.getIntervalSeconds(), flow.getWindowMinutes(),
                    firstWindowStart, startTime);
        }
    }

    private void cancelAllFutures() {
        for (ScheduledFuture<?> f : activeFutures) {
            f.cancel(false);
        }
        activeFutures.clear();
        log.debug("Cancelled {} scheduled flow tasks", activeFutures.size());
    }

    // ── Flow execution ────────────────────────────────────────────────────────

    private void runFlow(AgentFlowProperties.FlowConfig flow) {
        Span span = buildFlowSpan(flow);

        try (Scope ignored = span != null ? span.makeCurrent() : Scope.noop()) {
            Instant now = Instant.now();
            Instant windowStart = lastExecuted.get(flow.getName()).get();
            long effWindowSec = effectiveWindowSeconds.get(flow.getName()).get();
            Instant windowEnd = windowStart.plusSeconds(effWindowSec);

            final long JITTER_TOLERANCE_SECONDS = 5L;
            if (windowEnd.isAfter(now.plusSeconds(JITTER_TOLERANCE_SECONDS))) {
                log.debug("Flow '{}': window end {} is in the future – skipping this cycle",
                        flow.getName(), windowEnd);
                return;
            }

            Instant queryEnd = windowEnd.isAfter(now) ? now : windowEnd;
            AgentFlowProperties.DataSource dataSource = resolveDataSource(flow);

            log.info("Flow '{}' [{}→{}]: executing window {} → {} (effective={}s, configured={}min)",
                    flow.getName(),
                    dataSource.name(),
                    resolveFlowType(flow).name(),
                    windowStart, queryEnd, effWindowSec, flow.getWindowMinutes());

            String execId = UUID.randomUUID().toString();
            String windowFromStr = ISO_FMT.format(windowStart);
            String windowToStr = ISO_FMT.format(queryEnd);

            List<MonitoringEntry> data = fetchDataForWindow(flow, dataSource, windowStart, queryEnd);

            if (data.isEmpty()) {
                log.debug("Flow '{}': no data in window {} → {} – keeping window, will retry next cycle",
                        flow.getName(), windowFromStr, windowToStr);
                return;
            }

            ExclusionResult exclusionResult = applyLogExclusionsIfNeeded(flow, dataSource, data);
            if (exclusionResult.excludedCount() > 0) {
                log.info("Flow '{}': exclusion rules suppressed {}/{} log lines (rules: {})",
                        flow.getName(), exclusionResult.excludedCount(), data.size(),
                        exclusionResult.matchedRuleDescriptions());
                data = exclusionResult.filteredData();
            }

            if (data.isEmpty()) {
                WindowContext wc = new WindowContext(
                        execId, now, windowFromStr, windowToStr, effWindowSec, windowEnd);
                handleAllExcluded(flow, dataSource, wc, exclusionResult);
                return;
            }

            if (dataSource == AgentFlowProperties.DataSource.LOKI) {
                logSourceRegistry.observeLogs(data, flow.getName());
            }

            lastExecuted.get(flow.getName()).set(windowEnd);

            AgentFlowProperties.FlowType flowType = resolveFlowType(flow);
            FlowExecutionContext ctx = new FlowExecutionContext(
                    execId, now, windowFromStr, windowToStr, data, effWindowSec, exclusionResult);

            applySpanWindowAttributes(span, windowFromStr, windowToStr, data.size());
            executeFlowType(flow, flowType, dataSource, ctx);

        } catch (Exception e) {
            log.error("Flow '{}' execution failed: {}", flow.getName(), e.getMessage(), e);
            if (span != null) {
                span.recordException(e);
                span.setStatus(StatusCode.ERROR, e.getMessage());
            }
        } finally {
            if (span != null) span.end();
        }
    }

    private Span buildFlowSpan(AgentFlowProperties.FlowConfig flow) {
        if (flowTracer == null) {
            return null;
        }
        return flowTracer.spanBuilder("orbit.flow.execute")
                .setAttribute("orbit.flow.name",   flow.getName())
                .setAttribute("orbit.flow.type",   resolveFlowType(flow).name())
                .setAttribute("orbit.flow.source", resolveDataSource(flow).name())
                .startSpan();
    }

    private AgentFlowProperties.DataSource resolveDataSource(AgentFlowProperties.FlowConfig flow) {
        return flow.getSource() != null
                ? flow.getSource()
                : AgentFlowProperties.DataSource.LOKI;
    }

    private AgentFlowProperties.FlowType resolveFlowType(AgentFlowProperties.FlowConfig flow) {
        return flow.getFlowType() != null
                ? flow.getFlowType()
                : AgentFlowProperties.FlowType.LLM;
    }

    private ExclusionResult applyLogExclusionsIfNeeded(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource dataSource,
            List<MonitoringEntry> data) {
        if (dataSource != AgentFlowProperties.DataSource.LOKI
                || flow.getLogExclusions() == null
                || flow.getLogExclusions().isEmpty()) {
            return ExclusionResult.NONE;
        }
        return applyLogExclusions(flow, data);
    }

    private void handleAllExcluded(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource dataSource,
            WindowContext wc,
            ExclusionResult exclusionResult) {

        int originalCount = exclusionResult.excludedCount();
        String lokiMessage = (flow.getLokiMessage() != null && !flow.getLokiMessage().isBlank())
                ? flow.getLokiMessage().trim()
                : null;
        String lokiSeverity = flow.getLokiSeverity() != null
                ? flow.getLokiSeverity()
                : DEFAULT_LOKI_SEVERITY;

        FlowExecution excludedExec = FlowExecution.builder()
                .id(wc.execId())
                .flowName(flow.getName())
                .flowDescription(flow.getDescription())
                .flowType(resolveFlowType(flow).name())
                .source(dataSource.name())
                .windowFrom(wc.windowFrom())
                .windowTo(wc.windowTo())
                .executedAt(ISO_FMT.format(wc.executedAt()))
                .executedAtMillis(wc.executedAt().toEpochMilli())
                .logLineCount(originalCount)
                .effectiveWindowSeconds(wc.effectiveWindowSeconds())
                .configuredWindowSeconds(flow.getWindowMinutes() * 60L)
                .status(FlowExecution.ExecutionStatus.EXCLUDED)
                .summary("All " + originalCount + " log line(s) suppressed by exclusion rule(s): "
                        + String.join(", ", exclusionResult.matchedRuleDescriptions()))
                .exclusionMatched(true)
                .excludedLineCount(originalCount)
                .matchedExclusions(exclusionResult.matchedRuleDescriptions())
                .lokiSeverity(lokiSeverity)
                .lokiMessage(lokiMessage)
                .build();

        lastExecuted.get(flow.getName()).set(wc.windowEnd());
        storeExecution(flow.getName(), excludedExec);
        notifyListeners(excludedExec);
        log.info("Flow '{}': all {} log line(s) excluded – skipping analysis and Loki push",
                flow.getName(), originalCount);
    }

    private void applySpanWindowAttributes(Span span, String windowFromStr, String windowToStr, int dataCount) {
        if (span == null) {
            return;
        }
        span.setAttribute("orbit.window.from", windowFromStr);
        span.setAttribute("orbit.window.to",   windowToStr);
        span.setAttribute("orbit.data.count",  (long) dataCount);
    }

    // ── Flow type execution ───────────────────────────────────────────────────

    private void executeFlowType(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.FlowType flowType,
            AgentFlowProperties.DataSource dataSource,
            FlowExecutionContext ctx) {

        switch (flowType) {
            case REGEX:
                executeRegexFlowType(flow, dataSource, ctx);
                break;
            case CONDITION:
                executeConditionFlowType(flow, dataSource, ctx);
                break;
            case JS:
                executeJsFlowType(flow, dataSource, ctx);
                break;
            case JUDGING:
                executeJudgingFlowType(flow, dataSource, ctx);
                break;
            case LLM_LOG_JS:
                executeLlmLogJsFlowType(flow, dataSource, ctx);
                break;
            case LLM:
            default:
                executeLlmFlowType(flow, dataSource, ctx);
                break;
        }
    }

    // ── REGEX flow type ───────────────────────────────────────────────────────

    private void executeRegexFlowType(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource dataSource,
            FlowExecutionContext ctx) {

        FlowExecution execution = buildBaseExecution(flow, dataSource, ctx, AgentFlowProperties.FlowType.REGEX);

        storeExecution(flow.getName(), execution);
        notifyListeners(execution);

        FlowExecution regexResult = executeRegexFlow(flow, execution, ctx.data());
        storeExecution(flow.getName(), regexResult);
        notifyListeners(regexResult);

        String regexOutcome = deriveWindowOutcome(regexResult.getFindings());
        if (dataSource == AgentFlowProperties.DataSource.LOKI) {
            logSourceRegistry.recordWindowResult(ctx.data(), regexOutcome,
                    regexResult.getFindings(), regexResult.getExecutedAtMillis(), flow.getName());
        }

        String lokiPayload = lokiReporter.reportExecution(regexResult);
        if (lokiPayload != null) {
            FlowExecution withLoki = regexResult.toBuilder().lokiPayload(lokiPayload).build();
            storeExecution(flow.getName(), withLoki);
            notifyListeners(withLoki);
        }
    }

    // ── CONDITION flow type ───────────────────────────────────────────────────

    private void executeConditionFlowType(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource dataSource,
            FlowExecutionContext ctx) {

        FlowExecution execution = buildBaseExecution(flow, dataSource, ctx, AgentFlowProperties.FlowType.CONDITION);

        storeExecution(flow.getName(), execution);
        notifyListeners(execution);

        FlowExecution condResult = executeConditionFlow(flow, execution, ctx.data());
        storeExecution(flow.getName(), condResult);
        notifyListeners(condResult);

        if (condResult.getStatus() == FlowExecution.ExecutionStatus.OK) {
            // Condition cleared → reset suppression state so the next HIT always alerts immediately.
            conditionLastAlertFingerprint.remove(flow.getName());
            conditionLastAlertedAt.remove(flow.getName());
        } else if (condResult.getStatus() == FlowExecution.ExecutionStatus.ANOMALIES_FOUND
                && shouldPushConditionAlert(flow, condResult)) {
            String lokiPayload = lokiReporter.reportExecution(condResult);
            if (lokiPayload != null) {
                conditionLastAlertedAt.put(flow.getName(), Instant.now());
                conditionLastAlertFingerprint.put(flow.getName(), buildAlertFingerprint(condResult));
                FlowExecution withLoki = condResult.toBuilder().lokiPayload(lokiPayload).build();
                storeExecution(flow.getName(), withLoki);
                notifyListeners(withLoki);
            }
        }
    }

    /**
     * Decide whether to push a CONDITION flow's ANOMALIES_FOUND result to Loki.
     *
     * <p>A push is allowed when ANY of the following is true:
     * <ol>
     *   <li>This is the first alert for the flow (no previous push recorded).</li>
     *   <li>The alert fingerprint changed — a different set of series is now firing,
     *       meaning the fault state changed (new node down, previously-down node recovered
     *       while another took over, etc.).</li>
     *   <li>The configured cooldown window has elapsed since the last push — acts as a
     *       periodic reminder that the fault is still active.</li>
     * </ol>
     *
     * <p>When cooldown is 0, suppression is disabled and every ANOMALIES_FOUND interval
     * produces a Loki push (original behaviour).
     */
    private boolean shouldPushConditionAlert(AgentFlowProperties.FlowConfig flow,
                                             FlowExecution condResult) {
        int cooldownMinutes = flow.getConditionAlertCooldownMinutes();
        if (cooldownMinutes <= 0) {
            return true; // suppression disabled
        }

        int currentFingerprint = buildAlertFingerprint(condResult);
        Integer lastFingerprint = conditionLastAlertFingerprint.get(flow.getName());
        Instant lastAlertedAt  = conditionLastAlertedAt.get(flow.getName());

        // First ever alert for this flow
        if (lastAlertedAt == null) {
            log.debug("Flow '{}': CONDITION first alert – pushing to Loki", flow.getName());
            return true;
        }

        // Alert state changed (different series firing)
        if (!Objects.equals(currentFingerprint, lastFingerprint)) {
            log.debug("Flow '{}': CONDITION alert fingerprint changed ({} → {}) – pushing to Loki",
                    flow.getName(), lastFingerprint, currentFingerprint);
            return true;
        }

        // Same state – check cooldown
        long minutesSinceLast = Duration.between(lastAlertedAt, Instant.now()).toMinutes();
        if (minutesSinceLast >= cooldownMinutes) {
            log.debug("Flow '{}': CONDITION cooldown elapsed ({} min >= {} min) – pushing reminder to Loki",
                    flow.getName(), minutesSinceLast, cooldownMinutes);
            return true;
        }

        log.debug("Flow '{}': CONDITION alert suppressed – same fingerprint, {}m < {}m cooldown",
                flow.getName(), minutesSinceLast, cooldownMinutes);
        return false;
    }

    /**
     * Matches the numeric value assignment inside a CONDITION finding's evidence string,
     * e.g. the {@code = 225.8571} in
     * {@code litellm_failed_requests_1h{job="litellm-metrics"} = 225.8571 (threshold: > 50)}.
     * The matched value is replaced during fingerprint computation so a series whose value
     * merely fluctuates is still recognised as the "same fault".
     */
    private static final Pattern FINGERPRINT_METRIC_VALUE =
            Pattern.compile("\\s=\\s*[-+]?\\d+(?:\\.\\d+)?(?:[eE][-+]?\\d+)?");

    /**
     * Compute an integer fingerprint representing the current alert state of a CONDITION
     * flow execution. The fingerprint is derived from the identity of the firing series
     * (metric name + labels + threshold) rather than from their live values, so a persistent
     * fault whose metric value merely fluctuates keeps the same fingerprint and is suppressed
     * by the cooldown. Evidence format example:
     * {@code up{instance="10.x.x.x"} = 0 (threshold: == 0.0)}.
     *
     * <p>Two executions firing the same set of series produce the same fingerprint, while a
     * genuinely new series (another node down, a different route failing) changes it and
     * therefore re-alerts immediately.
     */
    private int buildAlertFingerprint(FlowExecution execution) {
        if (execution.getFindings() == null || execution.getFindings().isEmpty()) {
            return 0;
        }
        return execution.getFindings().stream()
                .map(f -> f.getEvidence() != null ? f.getEvidence() : f.getDescription())
                .filter(Objects::nonNull)
                .map(AgentFlowService::normalizeFingerprintText)
                .sorted()
                .collect(Collectors.joining("|"))
                .hashCode();
    }

    /**
     * Strip the live numeric metric value out of an evidence string so that only the series
     * identity (metric name + labels + threshold) contributes to the alert fingerprint.
     * Label values are always quoted and never numeric, so only the metric value assignment
     * is affected; a series that is not a CONDITION finding is left unchanged.
     *
     * @param text evidence or description text of a fired finding
     * @return the same text with any numeric value assignment collapsed to {@code =*}
     */
    static String normalizeFingerprintText(String text) {
        return text == null ? null : FINGERPRINT_METRIC_VALUE.matcher(text).replaceAll(" =*");
    }

    /**
     * Derives the window outcome from the highest severity finding:
     * <ul>
     *   <li>{@code critical} → "troubled" (hard signal: OOM, fatal, disk-full)</li>
     *   <li>{@code high} / {@code medium} → "noisy" (generic noise)</li>
     *   <li>no findings → "clean"</li>
     * </ul>
     */
    private String deriveWindowOutcome(List<FlowExecution.Finding> findings) {
        if (findings == null || findings.isEmpty()) {
            return WINDOW_RESULT_CLEAN;
        }
        for (FlowExecution.Finding f : findings) {
            if (f.getSeverity() != null && "critical".equalsIgnoreCase(f.getSeverity())) {
                return WINDOW_RESULT_TROUBLED;
            }
        }
        return WINDOW_RESULT_NOISY;
    }

    // ── JS flow type ──────────────────────────────────────────────────────────

    private void executeJsFlowType(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource dataSource,
            FlowExecutionContext ctx) {

        String tempoTraceIds = null;
        String tempoSpanIds = null;
        if (dataSource == AgentFlowProperties.DataSource.TEMPO) {
            tempoTraceIds = ctx.data().stream()
                    .map(e -> e.getTraceId() != null ? e.getTraceId() : "")
                    .filter(id -> !id.isEmpty())
                    .distinct()
                    .collect(Collectors.joining(","));
            tempoSpanIds = ctx.data().stream()
                    .map(e -> e.getSpanId() != null ? e.getSpanId() : "")
                    .filter(id -> !id.isEmpty())
                    .distinct()
                    .collect(Collectors.joining(","));
        }

        FlowExecution execution = buildBaseExecution(flow, dataSource, ctx, AgentFlowProperties.FlowType.JS)
                .toBuilder()
                .tempoTraceIds(tempoTraceIds)
                .tempoSpanIds(tempoSpanIds)
                .build();

        storeExecution(flow.getName(), execution);
        notifyListeners(execution);

        FlowExecution jsResult = executeJsFlow(flow, execution, ctx.data(), dataSource, ctx.windowFromStr(), ctx.windowToStr());
        storeExecution(flow.getName(), jsResult);
        notifyListeners(jsResult);

        String jsOutcome = jsResult.getStatus() == FlowExecution.ExecutionStatus.ANOMALIES_FOUND
                ? WINDOW_RESULT_TROUBLED : WINDOW_RESULT_CLEAN;
        if (dataSource == AgentFlowProperties.DataSource.LOKI) {
            logSourceRegistry.recordWindowResult(ctx.data(), jsOutcome,
                    jsResult.getFindings(), jsResult.getExecutedAtMillis(), flow.getName());
        }

        String lokiPayload = lokiReporter.reportExecution(jsResult);
        if (lokiPayload != null) {
            FlowExecution withLoki = jsResult.toBuilder().lokiPayload(lokiPayload).build();
            storeExecution(flow.getName(), withLoki);
            notifyListeners(withLoki);
        }
    }

    // ── JUDGING flow type ─────────────────────────────────────────────────────

    private void executeJudgingFlowType(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource dataSource,
            FlowExecutionContext ctx) {

        if (dataSource != AgentFlowProperties.DataSource.LLM_LOG) {
            log.warn("Flow '{}': JUDGING flow requires LLM_LOG source, but got {}",
                     flow.getName(), dataSource.name());
            return;
        }

        log.info("Flow '{}': JUDGING mode - fetching LLM logs for judgment", flow.getName());

        int judgmentCount = flow.getJudgmentLimit() > 0 ? flow.getJudgmentLimit() : 5;
        String sqlFilter = flow.getSqlQuery() != null ? flow.getSqlQuery().trim() : "";
        int lookbackDays = flow.getSqlLookbackDays() > 0 ? flow.getSqlLookbackDays() : 7;
        List<sk.innovaite.orbit.entity.LlmLogEntity> judgmentLogs =
                llmLogRepository.findByQuery(judgmentCount, sqlFilter, lookbackDays);

        // Build and broadcast the PENDING execution first so the run is always visible
        // on the AGENT screen regardless of whether SQL returns rows — mirrors LLM_LOG_JS behaviour.
        FlowExecution execution = buildBaseExecution(flow, dataSource, ctx, AgentFlowProperties.FlowType.JUDGING);
        storeExecution(flow.getName(), execution);
        notifyListeners(execution);

        if (judgmentLogs.isEmpty()) {
            log.warn("Flow '{}': No LLM logs found for judgment - marking as NO_LOGS", flow.getName());
            FlowExecution noData = execution.toBuilder()
                    .status(FlowExecution.ExecutionStatus.NO_LOGS)
                    .summary("No LLM log rows matched the configured SQL filter / lookback window")
                    .build();
            storeExecution(flow.getName(), noData);
            notifyListeners(noData);
            return;
        }

        log.info("Flow '{}': Found {} judgment logs, proceeding with judgment analysis",
                 flow.getName(), judgmentLogs.size());

        FlowExecution judgmentResult = executeJudgingFlow(flow, execution, judgmentLogs);
        storeExecution(flow.getName(), judgmentResult);
        notifyListeners(judgmentResult);

        String lokiPayload = lokiReporter.reportExecution(judgmentResult);
        if (lokiPayload != null) {
            FlowExecution withLoki = judgmentResult.toBuilder().lokiPayload(lokiPayload).build();
            storeExecution(flow.getName(), withLoki);
            notifyListeners(withLoki);
        }
    }

    // ── LLM_LOG_JS flow type ──────────────────────────────────────────────────

    /**
     * Entry point for LLM_LOG_JS flows.
     * Fetches LLM log rows from the orbit_llm_logs DB using the configured SQL filter,
     * then evaluates the JS script once per row with {@code request} and {@code response}
     * available as parsed JSON objects.
     */
    private void executeLlmLogJsFlowType(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource dataSource,
            FlowExecutionContext ctx) {

        if (dataSource != AgentFlowProperties.DataSource.LLM_LOG) {
            log.warn("Flow '{}': LLM_LOG_JS flow requires LLM_LOG source, but got {}",
                     flow.getName(), dataSource.name());
            return;
        }

        int limit = flow.getJudgmentLimit() > 0 ? flow.getJudgmentLimit() : 10;
        String sqlWhere = flow.getSqlQuery();
        int lookbackDays = flow.getSqlLookbackDays() > 0 ? flow.getSqlLookbackDays() : 7;

        log.info("Flow '{}': LLM_LOG_JS mode – fetching up to {} rows, lookbackDays={} (filter: {})",
                 flow.getName(), limit, lookbackDays, sqlWhere == null || sqlWhere.isBlank() ? "(none)" : sqlWhere);

        List<sk.innovaite.orbit.entity.LlmLogEntity> logs =
                llmLogRepository.findByQuery(limit, sqlWhere, lookbackDays);

        List<MonitoringEntry> dummyData = logs.stream()
                .map(e -> MonitoringEntry.builder().message("llm-log-row").build())
                .collect(Collectors.toList());

        FlowExecutionContext ctxWithData = new FlowExecutionContext(
                ctx.execId(), ctx.executedAt(), ctx.windowFromStr(), ctx.windowToStr(),
                dummyData, ctx.effWindowSec(), ExclusionResult.NONE);

        FlowExecution execution = buildBaseExecution(flow, dataSource, ctxWithData, AgentFlowProperties.FlowType.LLM_LOG_JS);

        storeExecution(flow.getName(), execution);
        notifyListeners(execution);

        if (logs.isEmpty()) {
            log.warn("Flow '{}': LLM_LOG_JS – no rows matched the SQL filter, skipping", flow.getName());
            FlowExecution noData = execution.toBuilder()
                    .status(FlowExecution.ExecutionStatus.NO_LOGS)
                    .summary("No LLM log rows matched the configured SQL filter")
                    .build();
            storeExecution(flow.getName(), noData);
            notifyListeners(noData);
            return;
        }

        FlowExecution jsResult = executeLlmLogJsFlow(flow, execution, logs, ctx.windowFromStr(), ctx.windowToStr());
        storeExecution(flow.getName(), jsResult);
        notifyListeners(jsResult);

        String lokiPayload = lokiReporter.reportExecution(jsResult);
        if (lokiPayload != null) {
            FlowExecution withLoki = jsResult.toBuilder().lokiPayload(lokiPayload).build();
            storeExecution(flow.getName(), withLoki);
            notifyListeners(withLoki);
        }
    }

    /**
     * Execute the JS script once per LLM log row.
     * Each invocation receives:
     * <ul>
     *   <li>{@code request}  – parsed {@code request_payload} JSON (the full payload map)</li>
     *   <li>{@code response} – parsed {@code response_payload} JSON (the full payload map)</li>
     *   <li>{@code windowFrom} / {@code windowTo} – analysis window timestamps</li>
     * </ul>
     * The script must return {@code {status, summary, findings[]}}.
     */
    private FlowExecution executeLlmLogJsFlow(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution base,
            List<sk.innovaite.orbit.entity.LlmLogEntity> logs,
            String windowFrom,
            String windowTo) {

        String script = flow.getJsScript();
        if (script == null || script.isBlank()) {
            log.warn("Flow '{}': LLM_LOG_JS script is empty – returning OK", flow.getName());
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.OK)
                    .summary("LLM_LOG_JS script is empty – no analysis performed")
                    .build();
        }

        List<FlowExecution.Finding> allFindings = new ArrayList<>();
        boolean anyError = false;
        String errorMsg = null;
        int rowsProcessed = 0;

        for (sk.innovaite.orbit.entity.LlmLogEntity logEntry : logs) {
            ProcessLlmLogJsRowResult result = processLlmLogJsRow(flow, logEntry, script, windowFrom, windowTo);

            if (result.error()) {
                anyError = true;
                errorMsg = result.errorMessage();
                log.error("Flow '{}': LLM_LOG_JS script error on row {}: {}",
                        flow.getName(), logEntry.getRequestId(), errorMsg);
                break;
            }

            if (!result.findings().isEmpty()) {
                allFindings.addAll(result.findings());
            }
            rowsProcessed++;
        }

        if (anyError) {
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.ERROR)
                    .summary("LLM_LOG_JS script error: " + errorMsg)
                    .build();
        }

        FlowExecution.ExecutionStatus execStatus = allFindings.isEmpty()
                ? FlowExecution.ExecutionStatus.OK
                : FlowExecution.ExecutionStatus.ANOMALIES_FOUND;

        String summary = allFindings.isEmpty()
                ? "LLM_LOG_JS analysis complete – no anomalies in " + rowsProcessed + " rows"
                : "LLM_LOG_JS analysis found " + allFindings.size() + " anomaly(ies) across " + rowsProcessed + " rows";

        log.info("Flow '{}': LLM_LOG_JS complete – status={}, findings={}, rows={}",
                 flow.getName(), execStatus, allFindings.size(), rowsProcessed);

        return base.toBuilder()
                .status(execStatus)
                .summary(summary)
                .findings(allFindings.isEmpty() ? null : allFindings)
                .build();
    }

    private record ProcessLlmLogJsRowResult(
        boolean error,
        String errorMessage,
        List<FlowExecution.Finding> findings) {}

    private ProcessLlmLogJsRowResult processLlmLogJsRow(
            AgentFlowProperties.FlowConfig flow,
            sk.innovaite.orbit.entity.LlmLogEntity logEntry,
            String script, String windowFrom, String windowTo) {
        String requestJson;
        String responseJson;
        try {
            requestJson = objectMapper.writeValueAsString(
                    logEntry.getRequestPayload() != null ? logEntry.getRequestPayload() : Map.of());
            responseJson = objectMapper.writeValueAsString(
                    logEntry.getResponsePayload() != null ? logEntry.getResponsePayload() : Map.of());
        } catch (Exception e) {
            log.warn("Flow '{}': Failed to serialize payload for row {}: {}",
                    flow.getName(), logEntry.getRequestId(), e.getMessage());
            return new ProcessLlmLogJsRowResult(false, null, new ArrayList<>());
        }

        Map<String, Object> evalResult = runRhinoScriptWithRequestResponse(
                script, requestJson, responseJson, windowFrom, windowTo);

        if (evalResult.containsKey(KEY_ERROR)) {
            return new ProcessLlmLogJsRowResult(true, String.valueOf(evalResult.get(KEY_ERROR)), new ArrayList<>());
        }

        String rowStatus = String.valueOf(evalResult.getOrDefault(KEY_STATUS, DEFAULT_STATUS_OK));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawFindings =
                (List<Map<String, Object>>) evalResult.getOrDefault(KEY_FINDINGS, new ArrayList<>());

        if (STATUS_ANOMALIES_FOUND.equalsIgnoreCase(rowStatus)) {
            String rowContext = "model=" + (logEntry.getModel() != null ? logEntry.getModel() : "?")
                    + " request_id=" + (logEntry.getRequestId() != null ? logEntry.getRequestId() : "?");
            List<FlowExecution.Finding> findings = new ArrayList<>();
            for (Map<String, Object> f : rawFindings) {
                findings.add(buildLlmLogJsFinding(f, rowContext));
            }
            return new ProcessLlmLogJsRowResult(false, null, findings);
        }

        return new ProcessLlmLogJsRowResult(false, null, new ArrayList<>());
    }

    private FlowExecution.Finding buildLlmLogJsFinding(Map<String, Object> f, String rowContext) {
        String evidence = String.valueOf(f.getOrDefault(KEY_EVIDENCE, ""));
        return FlowExecution.Finding.builder()
                .severity(String.valueOf(f.getOrDefault(KEY_SEVERITY, DEFAULT_SEVERITY)))
                .description(String.valueOf(f.getOrDefault(KEY_DESCRIPTION, "")))
                .evidence(evidence.isBlank() ? rowContext : rowContext + " | " + evidence)
                .build();
    }

    /**
     * Run a JavaScript script with {@code request} and {@code response} as context variables.
     * Used by LLM_LOG_JS flows where each row has a separate request and response payload.
     *
     * @param script       the JavaScript source code
     * @param requestJson  JSON string for the {@code request} variable
     * @param responseJson JSON string for the {@code response} variable
     * @param windowFrom   window start timestamp
     * @param windowTo     window end timestamp
     * @return map with keys: status, summary, findings (or error)
     */
    private Map<String, Object> runRhinoScriptWithRequestResponse(
            String script, String requestJson, String responseJson,
            String windowFrom, String windowTo) {

        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Object evalResult = jsSandbox().execute((cx, scope) -> {
                // Inject: request (parsed JSON)
                String reqParseScript = JS_JSON_PARSE + objectMapper.writeValueAsString(requestJson) + ")";
                Object requestObj = cx.evaluateString(scope, reqParseScript, "<json-request>", 1, null);
                ScriptableObject.putProperty(scope, "request", requestObj);

                // Inject: response (parsed JSON)
                String respParseScript = JS_JSON_PARSE + objectMapper.writeValueAsString(responseJson) + ")";
                Object responseObj = cx.evaluateString(scope, respParseScript, "<json-response>", 1, null);
                ScriptableObject.putProperty(scope, "response", responseObj);

                // Inject: window timestamps
                ScriptableObject.putProperty(scope, "windowFrom", windowFrom);
                ScriptableObject.putProperty(scope, "windowTo", windowTo);

                // Wrap in IIFE so `return` works at top level
                String wrappedScript = JS_IIFE_PREFIX + script + JS_IIFE_SUFFIX;
                Object ev = cx.evaluateString(scope, wrappedScript, "<llm-log-js-flow>", 1, null);
                // Convert inside the sandbox thread while the Rhino context is still active
                return ev instanceof NativeObject nativeObj ? parseRhinoNativeObjectResult(nativeObj) : ev;
            });

            if (evalResult instanceof Map<?, ?> parsed) {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsedMap = (Map<String, Object>) parsed;
                result.putAll(parsedMap);
            } else if (evalResult == null) {
                result.put(KEY_STATUS, DEFAULT_STATUS_OK);
                result.put(KEY_SUMMARY, "Script returned null – treated as OK");
                result.put(KEY_FINDINGS, new ArrayList<>());
            } else {
                result.put(KEY_ERROR, "Script must return an object with {status, summary, findings}. Got: " + evalResult);
            }
        } catch (Exception e) {
            result.put(KEY_ERROR, "Script evaluation error: " + e.getMessage());
        }
        return result;
    }

    private Map<String, Object> parseRhinoNativeObjectResult(NativeObject nativeObj) {
        Map<String, Object> result = new LinkedHashMap<>();
        Object statusObj = nativeObj.get(KEY_STATUS, nativeObj);
        Object summaryObj = nativeObj.get(KEY_SUMMARY, nativeObj);
        Object findingsObj = nativeObj.get(KEY_FINDINGS, nativeObj);

        result.put(KEY_STATUS, statusObj != null ? statusObj.toString() : DEFAULT_STATUS_OK);
        result.put(KEY_SUMMARY, summaryObj != null ? summaryObj.toString() : "");

        List<Map<String, Object>> findings = new ArrayList<>();
        if (findingsObj instanceof NativeArray nativeArr) {
            for (int i = 0; i < (int) nativeArr.getLength(); i++) {
                Object item = nativeArr.get(i, nativeArr);
                if (item instanceof NativeObject findingObj) {
                    findings.add(parseRhinoFindingItem(findingObj));
                }
            }
        }
        result.put(KEY_FINDINGS, findings);
        return result;
    }

    private Map<String, Object> parseRhinoFindingItem(NativeObject findingObj) {
        Map<String, Object> finding = new LinkedHashMap<>();
        finding.put(KEY_SEVERITY, String.valueOf(findingObj.get(KEY_SEVERITY, findingObj)));
        finding.put(KEY_DESCRIPTION, String.valueOf(findingObj.get(KEY_DESCRIPTION, findingObj)));
        Object evObj = findingObj.get(KEY_EVIDENCE, findingObj);
        finding.put(KEY_EVIDENCE, evObj != null && !evObj.toString().equals(JS_UNDEFINED)
                ? evObj.toString() : "");
        return finding;
    }

    // ── LLM flow type ─────────────────────────────────────────────────────────

    private void executeLlmFlowType(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource dataSource,
            FlowExecutionContext ctx) {

        String dataContent;
        String tempoTraceIds = null;
        String tempoSpanIds = null;
        if (dataSource == AgentFlowProperties.DataSource.PROMETHEUS) {
            dataContent = buildMetricContent(ctx.data());
        } else if (dataSource == AgentFlowProperties.DataSource.TEMPO) {
            tempoTraceIds = ctx.data().stream()
                    .map(e -> e.getTraceId() != null ? e.getTraceId() : "")
                    .filter(id -> !id.isEmpty())
                    .distinct()
                    .collect(java.util.stream.Collectors.joining(","));
            tempoSpanIds = ctx.data().stream()
                    .map(e -> e.getSpanId() != null ? e.getSpanId() : "")
                    .filter(id -> !id.isEmpty())
                    .distinct()
                    .collect(java.util.stream.Collectors.joining(","));
            dataContent = buildTraceContent(ctx.data(), flow.getTempoJsonFilter());

            // Guard: if the JSON filter stripped every span to nothing, treat as NO_LOGS.
            // Sending empty/sentinel content to the LLM causes it to reply with
            // "No attributes found for evaluation" which Orbit then misclassifies as an
            // anomaly (high/critical).  This is always a false positive – no attributes
            // means no data to evaluate, not a real finding.
            if (NO_SPAN_CONTENT_SENTINEL.equals(dataContent)) {
                log.info("Flow '{}': Tempo filter '{}' produced no span content – skipping LLM call (NO_LOGS)",
                        flow.getName(), flow.getTempoJsonFilter());
                FlowExecution noDataExecution = buildBaseExecution(flow, dataSource, ctx, AgentFlowProperties.FlowType.LLM)
                        .toBuilder()
                        .status(FlowExecution.ExecutionStatus.NO_LOGS)
                        .summary("Tempo filter produced no span content – nothing to evaluate")
                        .tempoTraceIds(tempoTraceIds)
                        .tempoSpanIds(tempoSpanIds)
                        .build();
                storeExecution(flow.getName(), noDataExecution);
                notifyListeners(noDataExecution);
                // NO_LOGS is not pushed to Loki (reportExecution returns null for non-ANOMALIES_FOUND)
                return;
            }
        } else {
            dataContent = buildLogContent(ctx.data());
        }

        String builtPrompt = flow.getPrompt()
                .replace("{logs}", dataContent)
                .replace("{metrics}", dataContent)
                .replace("{traces}", dataContent)
                .replace("{from}", ctx.windowFromStr())
                .replace("{to}", ctx.windowToStr());

        FlowExecution execution = buildBaseExecution(flow, dataSource, ctx, AgentFlowProperties.FlowType.LLM)
                .toBuilder()
                .prompt(builtPrompt)
                .metricSnapshot(dataSource == AgentFlowProperties.DataSource.PROMETHEUS ? dataContent : null)
                .tempoTraceIds(tempoTraceIds)
                .tempoSpanIds(tempoSpanIds)
                .build();

        storeExecution(flow.getName(), execution);
        notifyListeners(execution);

        llmExecutor.execute(() -> callLlmAndUpdate(flow, execution, builtPrompt, ctx.data(),
                ctx.windowFromStr(), ctx.windowToStr(), dataSource));
    }

    // ── Base execution builder ────────────────────────────────────────────────

    private FlowExecution buildBaseExecution(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource dataSource,
            FlowExecutionContext ctx,
            AgentFlowProperties.FlowType flowType) {
        ExclusionResult er = ctx.exclusionResult() != null ? ctx.exclusionResult() : ExclusionResult.NONE;
        boolean hasExclusions = er.excludedCount() > 0;
        return FlowExecution.builder()
                .id(ctx.execId())
                .flowName(flow.getName())
                .flowDescription(flow.getDescription())
                .flowType(flowType.name())
                .source(dataSource.name())
                .windowFrom(ctx.windowFromStr())
                .windowTo(ctx.windowToStr())
                .executedAt(ISO_FMT.format(ctx.executedAt()))
                .executedAtMillis(ctx.executedAt().toEpochMilli())
                // logLineCount reflects the post-exclusion count (what was actually analysed)
                .logLineCount(ctx.data().size())
                .effectiveWindowSeconds(ctx.effWindowSec())
                .configuredWindowSeconds(flow.getWindowMinutes() * 60L)
                .status(FlowExecution.ExecutionStatus.PENDING)
                .lokiSeverity(flow.getLokiSeverity() != null ? flow.getLokiSeverity() : DEFAULT_LOKI_SEVERITY)
                .lokiMessage(flow.getLokiMessage() != null && !flow.getLokiMessage().isBlank() ? flow.getLokiMessage().trim() : null)
                .test(flow.isTest())
                .exclusionMatched(hasExclusions)
                .excludedLineCount(er.excludedCount())
                .matchedExclusions(hasExclusions ? er.matchedRuleDescriptions() : null)
                .build();
    }

    // ── Data fetching ─────────────────────────────────────────────────────────

    private List<MonitoringEntry> fetchDataForWindow(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.DataSource source,
            Instant from, Instant to) {
        try {
            if (source == AgentFlowProperties.DataSource.LLM_LOG) {
                // LLM_LOG: data is fetched directly in the flow-type handler (JUDGING / LLM_LOG_JS).
                // Return a single sentinel entry so the "no data" short-circuit in runFlow() is bypassed.
                // The actual DB query happens inside executeLlmLogJsFlowType / executeJudgingFlowType.
                MonitoringEntry sentinel = MonitoringEntry.builder()
                        .message("__llm_log_sentinel__")
                        .build();
                return Collections.singletonList(sentinel);
            } else if (source == AgentFlowProperties.DataSource.PROMETHEUS) {
                // Prometheus: instant query (no time range – returns current values)
                // We still use the window for scheduling but Prometheus instant queries
                // return the latest value at query time, not a range.
                String promql = flow.getPromqlQuery() != null && !flow.getPromqlQuery().isBlank()
                        ? flow.getPromqlQuery()
                        : "{__name__=~\".+\"}";
                String prometheusTarget = flow.getPrometheusTarget() != null
                        ? flow.getPrometheusTarget() : "app";
                return observability.prometheus().fetchWithQuery(promql, prometheusTarget);
            } else if (source == AgentFlowProperties.DataSource.TEMPO) {
                return fetchTempoSpansForWindow(flow, from, to);
            } else if (source == AgentFlowProperties.DataSource.OPENSEARCH) {
                return fetchOpenSearchForWindow(flow, from, to);
            } else {
                return observability.loki().fetchRange(flow.getLogQuery(), from, to, flow.getMaxLines());
            }
        } catch (Exception e) {
            log.warn("Flow '{}': failed to fetch data from {}: {}",
                    flow.getName(), source, e.getMessage());
            return Collections.emptyList();
        }
    }

    private List<MonitoringEntry> fetchOpenSearchForWindow(
            AgentFlowProperties.FlowConfig flow, Instant from, Instant to) {
        MonitoringProperties.OpenSearchProps osCfg = monitoringProperties.getOpenSearch();
        String index = flow.getOpensearchIndex() != null && !flow.getOpensearchIndex().isBlank()
                ? flow.getOpensearchIndex().trim() : osCfg.getDefaultIndex();
        String query = flow.getOpensearchQuery() != null && !flow.getOpensearchQuery().isBlank()
                ? flow.getOpensearchQuery().trim() : osCfg.getDefaultQuery();
        try {
            if (!objectMapper.readTree(query).isObject()) {
                throw new IllegalArgumentException("not a JSON object");
            }
        } catch (Exception e) {
            log.warn("Flow '{}': opensearch-query is not a valid JSON object, skipping fetch: {}",
                    flow.getName(), e.getMessage());
            return Collections.emptyList();
        }
        return observability.openSearch().searchRange(index, query, from, to, flow.getMaxLines());
    }

    private List<MonitoringEntry> fetchTempoSpansForWindow(
            AgentFlowProperties.FlowConfig flow, Instant from, Instant to) {
        String traceqlQuery = flow.getTempoQuery();
        List<MonitoringEntry> spans = observability.tempo().fetchSpans(from, to, traceqlQuery, 50);
        if (spans.size() > flow.getMaxLines()) {
            spans = spans.subList(0, flow.getMaxLines());
        }
        AgentFlowProperties.TempoSpanMode spanMode = flow.getTempoSpanMode() != null
                ? flow.getTempoSpanMode() : AgentFlowProperties.TempoSpanMode.ALL_SPANS;
        if (spanMode == AgentFlowProperties.TempoSpanMode.RANDOM_SPANS && !spans.isEmpty()) {
            int count = flow.getTempoRandomSpanCount() > 0 ? flow.getTempoRandomSpanCount() : 10;
            if (spans.size() > count) {
                List<MonitoringEntry> mutable = new ArrayList<>(spans);
                Collections.shuffle(mutable);
                spans = mutable.subList(0, count);
                log.debug("Flow '{}': RANDOM_SPANS – sampled {} of {} spans",
                        flow.getName(), count, spans.size() + (spans.size() - count));
            }
        }
        return spans;
    }

    // ── Log-exclusion filtering ───────────────────────────────────────────────

    /**
     * Apply the configured {@code log-exclusions} rules to the raw Loki data set.
     *
     * <p>Each entry in {@code data} is tested against every rule.  The first matching
     * rule eliminates the entry.  Entries that are not matched by any rule are kept in
     * the returned {@link ExclusionResult#filteredData()}.
     *
     * @param flow the flow configuration that carries the exclusion rules
     * @param data the raw log entries fetched from Loki
     * @return an {@link ExclusionResult} describing what was removed (never null)
     */
    private ExclusionResult applyLogExclusions(
            AgentFlowProperties.FlowConfig flow,
            List<MonitoringEntry> data) {

        List<AgentFlowProperties.LogExclusion> rules = flow.getLogExclusions();
        if (rules == null || rules.isEmpty()) {
            return ExclusionResult.NONE;
        }

        List<MonitoringEntry> kept = new ArrayList<>();
        Set<String> firedRuleKeys = new java.util.LinkedHashSet<>();

        for (MonitoringEntry entry : data) {
            String msg = entry.getMessage();
            if (msg == null) {
                kept.add(entry);
                continue;
            }

            AgentFlowProperties.LogExclusion matchingRule = findMatchingRule(rules, msg);
            if (matchingRule != null) {
                String ruleKey = buildRuleKey(matchingRule, matchingRule.getPattern());
                firedRuleKeys.add(ruleKey);
            } else {
                kept.add(entry);
            }
        }

        int excludedCount = data.size() - kept.size();
        if (excludedCount == 0) {
            return ExclusionResult.NONE;
        }
        return new ExclusionResult(kept, excludedCount, new ArrayList<>(firedRuleKeys));
    }

    /**
     * Finds the first rule that matches the given message.
     *
     * @param rules   the list of exclusion rules to check
     * @param message the message to match against
     * @return the first matching rule, or null if no rule matches
     */
    private AgentFlowProperties.LogExclusion findMatchingRule(
            List<AgentFlowProperties.LogExclusion> rules, String message) {
        for (AgentFlowProperties.LogExclusion rule : rules) {
            String pat = rule.getPattern();
            if (pat != null && !pat.isBlank() && matchesRule(rule, message, pat)) {
                return rule;
            }
        }
        return null;
    }

    /**
     * Checks if a rule matches the given message based on the rule's match type.
     *
     * @param rule    the exclusion rule with match type
     * @param message the message to check
     * @param pattern the pattern to match against
     * @return true if the message matches the rule, false otherwise
     */
    private boolean matchesRule(AgentFlowProperties.LogExclusion rule, String message, String pattern) {
        if (rule.getMatch() == AgentFlowProperties.MatchType.EQUALS) {
            return message.equals(pattern);
        }
        // CONTAINS (default)
        return message.contains(pattern);
    }

    /**
     * Builds a human-readable key for a matched rule.
     *
     * @param rule    the matched exclusion rule
     * @param pat     the pattern that matched
     * @return a human-readable string describing the rule
     */
    private String buildRuleKey(AgentFlowProperties.LogExclusion rule, String pat) {
        String matchLabel = rule.getMatch() == AgentFlowProperties.MatchType.EQUALS
                ? "equals" : "contains";
        String reasonSuffix = (rule.getReason() != null && !rule.getReason().isBlank())
                ? " (" + rule.getReason() + ")" : "";
        return matchLabel + ":\"" + pat + "\"" + reasonSuffix;
    }

    // ── CONDITION flow execution ──────────────────────────────────────────────

    /**
     * Execute a CONDITION-type flow: evaluate AND/OR metric threshold conditions
     * against the fetched Prometheus metric snapshot.
     * No LLM call is made.
     *
     * @param flow         the flow configuration (must have flowType == CONDITION)
     * @param base         the PENDING execution record to update
     * @param metrics      the fetched metric entries from Prometheus
     * @param windowFrom   ISO-8601 start of the window (for summary)
     * @param windowTo     ISO-8601 end of the window (for summary)
     * @return the completed execution record (OK or ANOMALIES_FOUND)
     */
    private FlowExecution executeConditionFlow(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution base,
            List<MonitoringEntry> metrics) {

        MetricConditionEvaluator.EvaluationResult result =
                conditionEvaluator.evaluate(flow, metrics);

        FlowExecution.ExecutionStatus status = result.hit
                ? FlowExecution.ExecutionStatus.ANOMALIES_FOUND
                : FlowExecution.ExecutionStatus.OK;

        if (result.hit) {
            log.info("Flow '{}': CONDITION HIT – {} (logic={}, conditions={})",
                    flow.getName(), result.summary,
                    flow.getConditionLogic(), flow.getConditions().size());
        } else {
            log.debug("Flow '{}': CONDITION no HIT – {}", flow.getName(), result.summary);
        }

        return base.toBuilder()
                .status(status)
                .summary(result.summary)
                .findings(result.findings.isEmpty() ? null : result.findings)
                .metricSnapshot(result.metricSnapshot)
                .build();
    }

    // ── JS flow execution ─────────────────────────────────────────────────────

    /**
     * Execute a JS-type flow: evaluate the user-defined JavaScript script against
     * the fetched data content. No LLM call is made – analysis is fully deterministic.
     *
     * <p>The script receives a {@code context} variable (a Java Map parsed from the
     * data JSON string) and must return a JSON-compatible object with:
     * <ul>
     *   <li>{@code status} – "ok" or "anomalies_found"</li>
     *   <li>{@code summary} – brief one-line summary</li>
     *   <li>{@code findings} – array of finding objects (may be empty)</li>
     * </ul>
     */
    private FlowExecution executeJsFlow(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution base,
            List<MonitoringEntry> data,
            AgentFlowProperties.DataSource dataSource,
            String windowFrom,
            String windowTo) {

        String script = flow.getJsScript();
        if (script == null || script.isBlank()) {
            log.warn("Flow '{}': JS script is empty – returning OK", flow.getName());
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.OK)
                    .summary("JS script is empty – no analysis performed")
                    .build();
        }

        try {
            if (dataSource == AgentFlowProperties.DataSource.TEMPO) {
                return executeJsFlowPerSpan(flow, base, data, script, windowFrom, windowTo);
            } else {
                return executeJsFlowBulk(flow, base, data, dataSource, script, windowFrom, windowTo);
            }
        } catch (Exception e) {
            log.error("Flow '{}': JS flow execution failed: {}", flow.getName(), e.getMessage(), e);
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.ERROR)
                    .summary("JS flow error: " + e.getMessage())
                    .errorMessage(e.getMessage())
                    .errorType(e.getClass().getName())
                    .build();
        }
    }

    private FlowExecution executeJsFlowPerSpan(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution base,
            List<MonitoringEntry> data,
            String script,
            String windowFrom, String windowTo) {

        java.util.List<TempoJsonFilter.GlobPattern> filterPatterns =
                TempoJsonFilter.parsePatterns(flow.getTempoJsonFilter());
        boolean filterActive = !filterPatterns.isEmpty();
        int spansProcessed = 0;
        List<FlowExecution.Finding> allFindings = new ArrayList<>();
        boolean anyError = false;
        String errorMsg = null;

        for (MonitoringEntry span : data) {
            SpanResult result = processSpan(span, filterActive, filterPatterns, script, windowFrom, windowTo);
            if (result.isError()) {
                anyError = true;
                errorMsg = result.error();
                log.error("Flow '{}': JS script error on span {}: {}",
                        flow.getName(), span.getSpanId(), errorMsg);
            } else if (result.findings() != null) {
                allFindings.addAll(result.findings());
                spansProcessed++;
            }
        }

        return buildPerSpanExecutionResult(base, flow, allFindings, spansProcessed, anyError, errorMsg);
    }

    private record SpanResult(List<FlowExecution.Finding> findings, String error) {
        static SpanResult skipped() { return new SpanResult(List.of(), null); }
        static SpanResult error(String msg) { return new SpanResult(null, msg); }
        static SpanResult ok(List<FlowExecution.Finding> f) { return new SpanResult(f, null); }
        boolean isError() { return error != null; }
    }

    private SpanResult processSpan(
            MonitoringEntry span,
            boolean filterActive,
            java.util.List<TempoJsonFilter.GlobPattern> filterPatterns,
            String script,
            String windowFrom,
            String windowTo) {

        String rawJson = span.getSpanJson();
        if (rawJson == null || rawJson.isBlank()) {
            return SpanResult.skipped();
        }

        String spanJson = resolveSpanJson(rawJson, filterActive, filterPatterns);
        if (spanJson == null) {
            return SpanResult.skipped();
        }

        Map<String, Object> evalResult = runRhinoScript(script, spanJson, windowFrom, windowTo);
        if (evalResult.containsKey(KEY_ERROR)) {
            return SpanResult.error(String.valueOf(evalResult.get(KEY_ERROR)));
        }

        String spanStatus = String.valueOf(evalResult.getOrDefault(KEY_STATUS, DEFAULT_STATUS_OK));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawFindings =
                (List<Map<String, Object>>) evalResult.getOrDefault(KEY_FINDINGS, new ArrayList<>());

        List<FlowExecution.Finding> findings = new ArrayList<>();
        collectSpanFindings(spanStatus, rawFindings, span, findings);
        return SpanResult.ok(findings);
    }

    private FlowExecution buildPerSpanExecutionResult(
            FlowExecution base,
            AgentFlowProperties.FlowConfig flow,
            List<FlowExecution.Finding> allFindings,
            int spansProcessed,
            boolean anyError,
            String errorMsg) {

        if (anyError) {
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.ERROR)
                    .summary("JS script error: " + errorMsg)
                    .build();
        }

        // Guard: if no spans were actually evaluated (all filtered out by tempo-json-filter),
        // treat as NO_LOGS.  An empty JS evaluation is not an anomaly – it is no data.
        if (spansProcessed == 0 && allFindings.isEmpty()) {
            log.info("Flow '{}': JS per-span evaluation processed 0 spans – Tempo filter '{}' may be too narrow (NO_LOGS)",
                    flow.getName(), flow.getTempoJsonFilter());
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.NO_LOGS)
                    .summary("Tempo filter produced no span content – nothing to evaluate")
                    .build();
        }

        FlowExecution.ExecutionStatus execStatus = allFindings.isEmpty()
                ? FlowExecution.ExecutionStatus.OK
                : FlowExecution.ExecutionStatus.ANOMALIES_FOUND;

        String summary = allFindings.isEmpty()
                ? "JS analysis complete – no anomalies in " + spansProcessed + " spans"
                : "JS analysis found " + allFindings.size() + " anomaly(ies) across " + spansProcessed + " spans";

        log.info("Flow '{}': JS per-span evaluation complete – status={}, findings={}, spans={}",
                flow.getName(), execStatus, allFindings.size(), spansProcessed);

        return base.toBuilder()
                .status(execStatus)
                .summary(summary)
                .findings(allFindings.isEmpty() ? null : allFindings)
                .build();
    }

    private String resolveSpanJson(
            String rawJson,
            boolean filterActive,
            java.util.List<TempoJsonFilter.GlobPattern> filterPatterns) {
        if (!filterActive) {
            return rawJson;
        }
        String filtered = TempoJsonFilter.applyFilter(rawJson, filterPatterns);
        if (isEffectivelyEmpty(filtered)) {
            return null;
        }
        return filtered;
    }

    private void collectSpanFindings(
            String spanStatus,
            List<Map<String, Object>> rawFindings,
            MonitoringEntry span,
            List<FlowExecution.Finding> allFindings) {
        if (!STATUS_ANOMALIES_FOUND.equalsIgnoreCase(spanStatus)) {
            return;
        }
        for (Map<String, Object> f : rawFindings) {
            allFindings.add(buildJsSpanFinding(f, span));
        }
    }

    private FlowExecution executeJsFlowBulk(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution base,
            List<MonitoringEntry> data,
            AgentFlowProperties.DataSource dataSource,
            String script,
            String windowFrom, String windowTo) {
        String dataJson;
        try {
            dataJson = objectMapper.writeValueAsString(data);
        } catch (Exception jsonEx) {
            dataJson = dataSource == AgentFlowProperties.DataSource.PROMETHEUS
                    ? buildMetricContent(data) : buildLogContent(data);
        }

        Map<String, Object> evalResult = runRhinoScript(script, dataJson, windowFrom, windowTo);
        if (evalResult.containsKey(KEY_ERROR)) {
            String errMsg = String.valueOf(evalResult.get(KEY_ERROR));
            log.error("Flow '{}': JS script error: {}", flow.getName(), errMsg);
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.ERROR)
                    .summary("JS script error: " + errMsg)
                    .build();
        }

        String status = String.valueOf(evalResult.getOrDefault(KEY_STATUS, DEFAULT_STATUS_OK));
        String summary = String.valueOf(evalResult.getOrDefault(KEY_SUMMARY, "JS analysis complete"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rawFindings = (List<Map<String, Object>>) evalResult.getOrDefault(KEY_FINDINGS, new ArrayList<>());

        List<FlowExecution.Finding> allFindings = new ArrayList<>();
        for (Map<String, Object> f : rawFindings) {
            allFindings.add(FlowExecution.Finding.builder()
                    .severity(String.valueOf(f.getOrDefault(KEY_SEVERITY, DEFAULT_SEVERITY)))
                    .description(String.valueOf(f.getOrDefault(KEY_DESCRIPTION, "")))
                    .evidence(String.valueOf(f.getOrDefault(KEY_EVIDENCE, "")))
                    .build());
        }

        FlowExecution.ExecutionStatus execStatus = STATUS_ANOMALIES_FOUND.equalsIgnoreCase(status)
                ? FlowExecution.ExecutionStatus.ANOMALIES_FOUND
                : FlowExecution.ExecutionStatus.OK;

        log.info("Flow '{}': JS bulk evaluation complete – status={}, findings={}",
                flow.getName(), execStatus, allFindings.size());

        return base.toBuilder()
                .status(execStatus)
                .summary(summary)
                .findings(allFindings.isEmpty() ? null : allFindings)
                .build();
    }

    private FlowExecution.Finding buildJsSpanFinding(Map<String, Object> f, MonitoringEntry span) {
        String evidence = String.valueOf(f.getOrDefault(KEY_EVIDENCE, ""));
        String spanCtx = "span=" + (span.getSpanId() != null ? span.getSpanId() : "?")
                + " trace=" + (span.getTraceId() != null ? span.getTraceId() : "?");
        return FlowExecution.Finding.builder()
                .severity(String.valueOf(f.getOrDefault(KEY_SEVERITY, DEFAULT_SEVERITY)))
                .description(String.valueOf(f.getOrDefault(KEY_DESCRIPTION, "")))
                .evidence(evidence.isBlank() ? spanCtx : spanCtx + " | " + evidence)
                .build();
    }

    /**
     * Evaluate a judgment JS script with plain-string origModelOutput and verifierModelOutput.
     * Used by the REST API test endpoint so users can test their judgment scripts in the editor.
     *
     * @param script              the JavaScript judgment script
     * @param origModelOutput     the original model response text (plain string)
     * @param verifierModelOutput the verifier model response text (plain string)
     * @return map with keys: similarity_percentage, judgment, summary, findings, rawOutput, error (if any)
     */
    public Map<String, Object> evaluateJudgmentJsScript(String script, String origModelOutput, String verifierModelOutput) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> evalResult = runJsComparison(script, origModelOutput, verifierModelOutput);
            if (evalResult.containsKey(KEY_ERROR)) {
                result.put(KEY_ERROR, evalResult.get(KEY_ERROR));
                return result;
            }
            result.put(KEY_SIMILARITY, evalResult.getOrDefault(KEY_SIMILARITY, 0.0));
            result.put(KEY_JUDGMENT, evalResult.getOrDefault(KEY_JUDGMENT, JUDGMENT_FAILURE));
            result.put(KEY_SUMMARY, evalResult.getOrDefault(KEY_SUMMARY, ""));
            result.put(KEY_FINDINGS, evalResult.getOrDefault(KEY_FINDINGS, new ArrayList<>()));
            result.put(KEY_RAW_OUTPUT, objectMapper.writeValueAsString(evalResult));
        } catch (Exception e) {
            result.put(KEY_ERROR, EVAL_ERROR_PREFIX + e.getMessage());
        }
        return result;
    }

    /**
     * Evaluate a LLM_LOG_JS script against provided request and response JSON strings.
     * Used by the REST API test endpoint for LLM_LOG_JS flow type.
     *
     * @param script       the JavaScript code to evaluate
     * @param requestJson  JSON string for the {@code request} variable
     * @param responseJson JSON string for the {@code response} variable
     * @return a map with keys: status, summary, findings, rawOutput, error (if any)
     */
    public Map<String, Object> evaluateLlmLogJsScript(String script, String requestJson, String responseJson) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> evalResult = runRhinoScriptWithRequestResponse(
                    script, requestJson, responseJson, "test", "test");
            if (evalResult.containsKey(KEY_ERROR)) {
                result.put(KEY_ERROR, evalResult.get(KEY_ERROR));
                return result;
            }
            result.put(KEY_STATUS, evalResult.getOrDefault(KEY_STATUS, DEFAULT_STATUS_OK));
            result.put(KEY_SUMMARY, evalResult.getOrDefault(KEY_SUMMARY, ""));
            result.put(KEY_FINDINGS, evalResult.getOrDefault(KEY_FINDINGS, new ArrayList<>()));
            result.put(KEY_RAW_OUTPUT, objectMapper.writeValueAsString(evalResult));
        } catch (Exception e) {
            result.put(KEY_ERROR, EVAL_ERROR_PREFIX + e.getMessage());
        }
        return result;
    }

    /**
     * Fetch a single sample row from orbit_llm_logs matching the given SQL WHERE clause.
     * Returns the request_payload and response_payload as pretty-printed JSON strings.
     * Used by the UI "Execute Query" button to populate test inputs.
     *
     * @param sqlWhereClause optional SQL WHERE fragment (e.g. {@code model_group = 'Gemma4-31b'})
     * @param lookbackDays   how many days back to search (must be &gt; 0; defaults to 7)
     * @return map with keys: requestJson, responseJson, model, requestId (empty map if no row found)
     */
    public Map<String, Object> fetchLlmLogSample(String sqlWhereClause, int lookbackDays) {
        return llmLogRepository.findFirstByQuery(sqlWhereClause, lookbackDays);
    }

    /**
     * Run a single verifier LLM call with the given prompt and model.
     * Used by the UI editor "Verifier Test" button to preview what the verifier model
     * would respond with, without triggering a full agent flow execution.
     *
     * @param verifierPrompt the fully-resolved prompt string (placeholders already substituted)
     * @param verifierModel  the model name to use; {@code null} falls back to the global active model
     * @return map with keys: {@code verifierModelOutput} (the model response text),
     *         {@code modelUsed} (the resolved model name), or {@code error} on failure
     */
    public Map<String, Object> runSingleVerifier(String verifierPrompt, String verifierModel) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            String modelUsed = llmService.resolveModelForFlow(verifierModel);
            String response  = llmService.sendPromptWithModel(verifierPrompt, modelUsed, null);
            result.put("verifierModelOutput", response);
            result.put("modelUsed", modelUsed);
        } catch (Exception e) {
            log.error("runSingleVerifier: LLM call failed", e);
            result.put(KEY_ERROR, e.getMessage());
        }
        return result;
    }

    /**
     * Run a single LLM judgment call with the given prompt template and model.
     * Used by the UI editor "LLM Judgement Test" button to preview what the judgment model
     * would respond with, without triggering a full agent flow execution.
     *
     * <p>The {@code judgmentPromptTemplate} may contain these placeholders:
     * <ul>
     *   <li>{@code {request}}          – extracted messages[] from rawRequest JSON</li>
     *   <li>{@code {originalResponse}} – the original model response text</li>
     *   <li>{@code {verifierResponse}} – the verifier model response text</li>
     *   <li>{@code {caseIndex}}        – fixed to "1" for single-call tests</li>
     * </ul>
     *
     * @param judgmentPromptTemplate the raw prompt template string (placeholders not yet substituted)
     * @param judgmentModel          the model to use for the judgment step; {@code null} falls back to verifierModel then global
     * @param verifierModel          the verifier model used as fallback when judgmentModel is blank/null
     * @param originalResponse       the original model response text (plain string)
     * @param verifierResponse       the verifier model response text (plain string)
     * @param rawRequest             the raw request_payload JSON string; messages[] will be extracted from it
     * @return map with keys: {@code similarity_percentage}, {@code judgment}, {@code reason},
     *         {@code rawOutput}, {@code modelUsed}, or {@code error} on failure
     */
    public Map<String, Object> runSingleJudgment(
            String judgmentPromptTemplate,
            String judgmentModel,
            String verifierModel,
            String originalResponse,
            String verifierResponse,
            String rawRequest) {

        Map<String, Object> result = new LinkedHashMap<>();
        try {
            // Resolve effective model: judgmentModel → verifierModel → global active model
            String effectiveModelInput = (judgmentModel != null && !judgmentModel.isBlank())
                    ? judgmentModel
                    : verifierModel;
            String modelUsed = llmService.resolveModelForFlow(effectiveModelInput);

            // Extract messages[] from rawRequest — same logic as extractOriginalRequest()
            String requestForPrompt;
            try {
                Object parsed = objectMapper.readValue(
                        rawRequest != null && !rawRequest.isBlank() ? rawRequest : "{}",
                        Object.class);
                Object messages = parsed instanceof java.util.Map<?, ?> m ? m.get("messages") : null;
                requestForPrompt = messages != null
                        ? objectMapper.writeValueAsString(messages)
                        : (rawRequest != null ? rawRequest : "{}");
            } catch (Exception e) {
                requestForPrompt = rawRequest != null ? rawRequest : "{}";
            }

            // Resolve all placeholders
            String resolvedPrompt = (judgmentPromptTemplate != null ? judgmentPromptTemplate : "")
                    .replace("{request}", requestForPrompt)
                    .replace("{originalResponse}", originalResponse != null ? originalResponse : "")
                    .replace("{verifierResponse}", verifierResponse != null ? verifierResponse : "")
                    .replace("{caseIndex}", "1");

            log.info("runSingleJudgment: calling model '{}', prompt length {} chars",
                    modelUsed, resolvedPrompt.length());

            String safeOutput = llmService.sendPromptWithModel(resolvedPrompt, modelUsed, null);

            // Extract structured fields from the LLM response
            double similarity = extractSimilarityPercentage(safeOutput);
            String judgment   = similarity >= 95 ? JUDGMENT_OK : JUDGMENT_FAILURE;

            // Try to extract "reason" from JSON in the response
            String reason = "";
            try {
                // Look for a JSON block inside the response text
                int jsonStart = safeOutput.indexOf('{');
                int jsonEnd   = safeOutput.lastIndexOf('}');
                if (jsonStart >= 0 && jsonEnd > jsonStart) {
                    @SuppressWarnings("unchecked")
                    java.util.Map<String, Object> parsed =
                            objectMapper.readValue(safeOutput.substring(jsonStart, jsonEnd + 1),
                                    java.util.Map.class);
                    Object r = parsed.get("reason");
                    if (r != null) reason = r.toString();
                    // Also pick up judgment / similarity from parsed JSON if present
                    Object j = parsed.get("judgment");
                    if (j != null) judgment = j.toString();
                    Object s = parsed.get("similarity_percentage");
                    if (s != null) {
                        try { similarity = Double.parseDouble(s.toString()); } catch (NumberFormatException ignored) {}
                    }
                }
            } catch (Exception ignored) {
                // Non-JSON response — keep extracted values
            }

            result.put(KEY_SIMILARITY, similarity);
            result.put(KEY_JUDGMENT, judgment);
            result.put("reason", reason);
            result.put(KEY_RAW_OUTPUT, safeOutput);
            result.put("modelUsed", modelUsed);

        } catch (Exception e) {
            log.error("runSingleJudgment: LLM call failed", e);
            result.put(KEY_ERROR, e.getMessage());
        }
        return result;
    }

    /**
     * Evaluate a JavaScript script against a given JSON input string.
     * Used by the REST API test endpoint to allow users to test their scripts.
     *
     * @param script    the JavaScript code to evaluate
     * @param inputJson the JSON string to pass as the {@code context} variable
     * @return a map with keys: status, summary, findings, rawOutput, error (if any)
     */
    public Map<String, Object> evaluateJsScript(String script, String inputJson) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Map<String, Object> evalResult = runRhinoScript(script, inputJson, "test", "test");
            if (evalResult.containsKey(KEY_ERROR)) {
                result.put(KEY_ERROR, evalResult.get(KEY_ERROR));
                return result;
            }
            result.put(KEY_STATUS, evalResult.getOrDefault(KEY_STATUS, DEFAULT_STATUS_OK));
            result.put(KEY_SUMMARY, evalResult.getOrDefault(KEY_SUMMARY, ""));
            result.put(KEY_FINDINGS, evalResult.getOrDefault(KEY_FINDINGS, new ArrayList<>()));
            result.put(KEY_RAW_OUTPUT, objectMapper.writeValueAsString(evalResult));
        } catch (Exception e) {
            result.put(KEY_ERROR, EVAL_ERROR_PREFIX + e.getMessage());
        }
        return result;
    }

    /**
     * Execute a JavaScript script using Mozilla Rhino (pure-Java JS engine).
     * Works on any JVM without requiring GraalVM or Nashorn.
     *
     * <p>The script receives:
     * <ul>
     *   <li>{@code context} – the parsed JSON data (as Java Maps/Lists)</li>
     *   <li>{@code windowFrom} – ISO-8601 start of the analysis window</li>
     *   <li>{@code windowTo}   – ISO-8601 end of the analysis window</li>
     * </ul>
     *
     * <p>The script must return an object with {@code status}, {@code summary}, and {@code findings}.
     *
     * @param script      the JavaScript source code
     * @param dataJson    the JSON string to parse and expose as {@code context}
     * @param windowFrom  window start timestamp
     * @param windowTo    window end timestamp
     * @return map with keys: status, summary, findings (or error)
     */
    private Map<String, Object> runRhinoScript(String script, String dataJson, String windowFrom, String windowTo) {
        Map<String, Object> result = new LinkedHashMap<>();
        try {
            Object evalResult = jsSandbox().execute((cx, scope) -> {
                Object contextObj = parseJsonToRhinoContext(cx, scope, dataJson);
                ScriptableObject.putProperty(scope, "context", contextObj);
                ScriptableObject.putProperty(scope, "windowFrom", windowFrom);
                ScriptableObject.putProperty(scope, "windowTo", windowTo);

                // Wrap script in IIFE so `return` works at top level
                String wrappedScript = JS_IIFE_PREFIX + script + JS_IIFE_SUFFIX;
                Object ev = cx.evaluateString(scope, wrappedScript, "<js-flow>", 1, null);

                // Convert Rhino NativeObject result to Java Map inside the sandbox thread
                if (ev instanceof NativeObject nativeObj) {
                    return parseRhinoScriptResult(nativeObj);
                }
                return "Script did not return an object. Got: " + Context.toString(ev);
            });

            if (evalResult instanceof Map<?, ?> parsed) {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsedMap = (Map<String, Object>) parsed;
                result.putAll(parsedMap);
            } else {
                result.put(KEY_ERROR, String.valueOf(evalResult));
            }
        } catch (Exception e) {
            result.put(KEY_ERROR, e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        }
        return result;
    }

    private Object parseJsonToRhinoContext(Context cx, Scriptable scope, String dataJson) {
        try {
            String jsonParseScript = JS_JSON_PARSE + objectMapper.writeValueAsString(dataJson) + ")";
            return cx.evaluateString(scope, jsonParseScript, "<json>", 1, null);
        } catch (Exception parseEx) {
            return Context.javaToJS(dataJson, scope);
        }
    }

    private Map<String, Object> parseRhinoScriptResult(NativeObject nativeObj) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(KEY_STATUS, rhinoToString(nativeObj, KEY_STATUS, DEFAULT_STATUS_OK));
        result.put(KEY_SUMMARY, rhinoToString(nativeObj, KEY_SUMMARY, "JS analysis complete"));

        Object findingsRaw = nativeObj.get(KEY_FINDINGS, nativeObj);
        List<Map<String, Object>> findings = collectRhinoFindings(findingsRaw);
        result.put(KEY_FINDINGS, findings);
        return result;
    }

    private List<Map<String, Object>> collectRhinoFindings(Object findingsRaw) {
        List<Map<String, Object>> findings = new ArrayList<>();
        if (findingsRaw instanceof NativeArray nativeArr) {
            for (int i = 0; i < (int) nativeArr.getLength(); i++) {
                Object item = nativeArr.get(i, nativeArr);
                Map<String, Object> f = new LinkedHashMap<>();
                if (item instanceof NativeObject fo) {
                    f.put(KEY_SEVERITY, rhinoToString(fo, KEY_SEVERITY, DEFAULT_SEVERITY));
                    f.put(KEY_DESCRIPTION, rhinoToString(fo, KEY_DESCRIPTION, ""));
                    f.put(KEY_EVIDENCE, rhinoToString(fo, KEY_EVIDENCE, ""));
                } else if (item != null && item != org.mozilla.javascript.Undefined.instance) {
                    f.put(KEY_SEVERITY, DEFAULT_SEVERITY);
                    f.put(KEY_DESCRIPTION, Context.toString(item));
                    f.put(KEY_EVIDENCE, "");
                } else {
                    continue;
                }
                findings.add(f);
            }
        }
        return findings;
    }

    private static String rhinoToString(NativeObject obj, String key, String defaultVal) {
        Object val = obj.get(key, obj);
        if (val == null || val == Scriptable.NOT_FOUND || val == org.mozilla.javascript.Undefined.instance) {
            return defaultVal;
        }
        return Context.toString(val);
    }

    // ── LLM flow execution ────────────────────────────────────────────────────

    /**
     * Call the LLM with the given data. If a context-window-exceeded error is detected,
     * shrink the effective window and retry with a smaller sub-window of the same data.
     * On success, attempt to grow the window back toward the configured maximum.
     */
    private void callLlmAndUpdate(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution execution,
            String prompt,
            List<MonitoringEntry> data,
            String windowFrom,
            String windowTo,
            AgentFlowProperties.DataSource dataSource) {

        long llmStart = System.currentTimeMillis();
        // Resolve the model: use flow-specific override if set and UP, otherwise fall back to global active
        String modelUsed = llmService.resolveModelForFlow(flow.getLlmModel());
        try {
            log.debug("Flow '{}': sending {} data entries to LLM (model: {}, flow-override: {})",
                    flow.getName(), data.size(), modelUsed, flow.getLlmModel());
            // Store the model name in the execution before the call so it's visible in PENDING state
            FlowExecution withModel = execution.toBuilder().llmModel(modelUsed).build();
            storeExecution(flow.getName(), withModel);
            notifyListeners(withModel);
            execution = withModel;

            String llmResponse = llmService.sendPromptWithModel(prompt, modelUsed, null);
            long llmDuration = System.currentTimeMillis() - llmStart;

            FlowExecution updated = parseLlmResponse(execution, llmResponse, llmDuration);
            storeExecution(flow.getName(), updated);
            notifyListeners(updated);

            // Update log-source registry with the LLM window outcome (Loki flows only)
            if (dataSource == AgentFlowProperties.DataSource.LOKI) {
                String llmOutcome = updated.getStatus() == FlowExecution.ExecutionStatus.ANOMALIES_FOUND
                        ? WINDOW_RESULT_TROUBLED : WINDOW_RESULT_CLEAN;
                logSourceRegistry.recordWindowResult(data, llmOutcome,
                        updated.getFindings(), updated.getExecutedAtMillis(), flow.getName());
            }

            String lokiPayload;
            if (flow.isLokiEntryPerSpan() && updated.getSpanResults() != null && !updated.getSpanResults().isEmpty()) {
                lokiPayload = lokiReporter.reportExecutionPerSpan(updated);
            } else {
                lokiPayload = lokiReporter.reportExecution(updated);
            }
            if (lokiPayload != null) {
                FlowExecution withLoki = updated.toBuilder().lokiPayload(lokiPayload).build();
                storeExecution(flow.getName(), withLoki);
                notifyListeners(withLoki);
            }

            // On success: record and potentially expand the window
            onLlmSuccess(flow);

        } catch (Exception e) {
            long llmDuration = System.currentTimeMillis() - llmStart;
            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();

            if (isContextWindowExceeded(errorMsg)) {
                // Mark the original execution as ERROR (context window exceeded – splitting into sub-windows)
                long currentEffective = effectiveWindowSeconds.get(flow.getName()).get();
                long newEffective = Math.max(MIN_WINDOW_SECONDS, currentEffective / 2);
                FlowExecution ctxErrExecution = execution.toBuilder()
                        .status(FlowExecution.ExecutionStatus.ERROR)
                        .errorMessage("Context window exceeded (prompt too large). Splitting into sub-windows of " + newEffective + "s and retrying.")
                        .llmDurationMs(llmDuration)
                        .build();
                storeExecution(flow.getName(), ctxErrExecution);
                notifyListeners(ctxErrExecution);

                // Adaptive: shrink window and retry with smaller sub-windows
                handleContextWindowExceeded(flow, execution, data, windowFrom, windowTo, llmDuration);
            } else {
                log.error("Flow '{}': LLM call failed: {}", flow.getName(), errorMsg);

                FlowExecution errExecution = execution.toBuilder()
                        .status(FlowExecution.ExecutionStatus.ERROR)
                        .errorMessage(errorMsg)
                        .errorType(e.getClass().getName())
                        .llmDurationMs(llmDuration)
                        .build();
                storeExecution(flow.getName(), errExecution);
                notifyListeners(errExecution);
            }
        }
    }

    /**
     * Detect whether the exception message indicates a context-window-exceeded error
     * from LiteLLM / the underlying model.
     */
    private boolean isContextWindowExceeded(String errorMsg) {
        if (errorMsg == null) return false;
        String lower = errorMsg.toLowerCase();
        return lower.contains("contextwindowexceeded") ||
               lower.contains("context window exceeded") ||
               lower.contains("context_window_exceeded") ||
               lower.contains("max input tokens") ||
               lower.contains("context length") ||
               lower.contains("too many tokens") ||
               lower.contains("maximum context");
    }

    /**
     * Handle a context-window-exceeded error by:
     * <ol>
     *   <li>Halving the effective window size (floor: {@value #MIN_WINDOW_SECONDS}s).</li>
     *   <li>Splitting the current data batch into two halves and retrying each half.</li>
     *   <li>Rewinding {@code lastExecuted} so the next scheduled cycle picks up from
     *       the correct position (the end of the successfully processed sub-window).</li>
     * </ol>
     */
    private void handleContextWindowExceeded(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution originalExecution,
            List<MonitoringEntry> data,
            String windowFrom,
            String windowTo,
            long llmDuration) {

        long currentEffective = effectiveWindowSeconds.get(flow.getName()).get();
        long newEffective = Math.max(MIN_WINDOW_SECONDS, currentEffective / 2);

        log.warn("Flow '{}': context window exceeded (effective={}s). Shrinking to {}s and retrying.",
                flow.getName(), currentEffective, newEffective);

        effectiveWindowSeconds.get(flow.getName()).set(newEffective);
        consecutiveSuccesses.get(flow.getName()).set(0);

        if (data.isEmpty()) {
            log.warn("Flow '{}': context window exceeded but no data to split – marking as error", flow.getName());
            FlowExecution errExecution = originalExecution.toBuilder()
                    .status(FlowExecution.ExecutionStatus.ERROR)
                    .errorMessage("Context window exceeded with empty data set – window shrunk to " + newEffective + "s")
                    .llmDurationMs(llmDuration)
                    .effectiveWindowSeconds(newEffective)
                    .build();
            storeExecution(flow.getName(), errExecution);
            notifyListeners(errExecution);
            return;
        }

        // Split the data list into halves and process each half as a separate sub-execution
        int mid = data.size() / 2;
        List<List<MonitoringEntry>> halves = new ArrayList<>();
        halves.add(data.subList(0, mid));
        halves.add(data.subList(mid, data.size()));

        // Compute sub-window timestamps by splitting the original window
        Instant origFrom = Instant.parse(windowFrom.replace("Z", "") + "Z");
        Instant origTo   = Instant.parse(windowTo.replace("Z", "") + "Z");
        long totalSeconds = origTo.getEpochSecond() - origFrom.getEpochSecond();
        long halfSeconds  = Math.max(1, totalSeconds / 2);

        Instant[] subStarts = { origFrom, origFrom.plusSeconds(halfSeconds) };
        Instant[] subEnds   = { origFrom.plusSeconds(halfSeconds), origTo };

        boolean anySuccess = false;
        Instant lastSuccessfulEnd = origFrom;

        for (int i = 0; i < halves.size(); i++) {
            List<MonitoringEntry> subData = halves.get(i);
            if (subData.isEmpty()) continue;

            String subFrom = ISO_FMT.format(subStarts[i]);
            String subTo   = ISO_FMT.format(subEnds[i]);

            String subExecId = UUID.randomUUID().toString();
            Instant subExecutedAt = Instant.now();

            FlowExecution subExecution = FlowExecution.builder()
                    .id(subExecId)
                    .flowName(flow.getName())
                    .flowDescription(flow.getDescription())
                    .source(originalExecution.getSource())
                    .windowFrom(subFrom)
                    .windowTo(subTo)
                    .executedAt(ISO_FMT.format(subExecutedAt))
                    .executedAtMillis(subExecutedAt.toEpochMilli())
                    .logLineCount(subData.size())
                    .effectiveWindowSeconds(newEffective)
                    .configuredWindowSeconds(flow.getWindowMinutes() * 60L)
                    .status(FlowExecution.ExecutionStatus.PENDING)

                    .lokiSeverity(flow.getLokiSeverity() != null ? flow.getLokiSeverity() : DEFAULT_LOKI_SEVERITY)
                    .lokiMessage(flow.getLokiMessage() != null && !flow.getLokiMessage().isBlank() ? flow.getLokiMessage().trim() : null)
                    .build();

            storeExecution(flow.getName(), subExecution);
            notifyListeners(subExecution);

            boolean subSuccess = retrySubWindow(flow, subExecution, subData, subFrom, subTo, newEffective);
            if (subSuccess) {
                anySuccess = true;
                lastSuccessfulEnd = subEnds[i];
            }
        }

        // Rewind lastExecuted to the end of the last successfully processed sub-window
        if (anySuccess) {
            lastExecuted.get(flow.getName()).set(lastSuccessfulEnd);
            log.info("Flow '{}': adaptive retry completed. lastExecuted rewound to {}",
                    flow.getName(), lastSuccessfulEnd);
        } else {
            // Nothing worked – rewind to original start so we try again next cycle
            lastExecuted.get(flow.getName()).set(origFrom);
            log.warn("Flow '{}': all sub-window retries failed. Rewinding to {} for next cycle.",
                    flow.getName(), origFrom);
        }
    }

    /**
     * Attempt to send a sub-window to the LLM. If it also exceeds the context window,
     * recursively halve again (down to {@value #MIN_WINDOW_SECONDS}s minimum).
     *
     * @return true if the sub-window was processed successfully
     */
    private boolean retrySubWindow(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution subExecution,
            List<MonitoringEntry> subData,
            String subFrom,
            String subTo,
            long currentWindowSec) {

        AgentFlowProperties.DataSource dataSource = flow.getSource() != null
                ? flow.getSource() : AgentFlowProperties.DataSource.LOKI;

        long llmStart = System.currentTimeMillis();
        try {
            String dataContent = dataSource == AgentFlowProperties.DataSource.PROMETHEUS
                    ? buildMetricContent(subData)
                    : buildLogContent(subData);

            String prompt = flow.getPrompt()
                    .replace("{logs}", dataContent)
                    .replace("{metrics}", dataContent)
                    .replace("{from}", subFrom)
                    .replace("{to}", subTo);

            // Resolve the model for this sub-window: respect flow-specific override with fallback
            String subModelUsed = llmService.resolveModelForFlow(flow.getLlmModel());

            // Store the prompt and model in the sub-execution so the UI can display it
            FlowExecution subWithPrompt = subExecution.toBuilder()
                    .prompt(prompt)
                    .llmModel(subModelUsed)
                    .build();
            storeExecution(flow.getName(), subWithPrompt);
            notifyListeners(subWithPrompt);
            subExecution = subWithPrompt;

            log.debug("Flow '{}': retrying sub-window {} → {} with {} entries (model: {})",
                    flow.getName(), subFrom, subTo, subData.size(), subModelUsed);

            String llmResponse = llmService.sendPromptWithModel(prompt, subModelUsed, null);
            long llmDuration = System.currentTimeMillis() - llmStart;

            FlowExecution updated = parseLlmResponse(subExecution, llmResponse, llmDuration);
            storeExecution(flow.getName(), updated);
            notifyListeners(updated);

            // Update log-source registry with the sub-window outcome (Loki flows only)
            if (dataSource == AgentFlowProperties.DataSource.LOKI) {
                String subOutcome = updated.getStatus() == FlowExecution.ExecutionStatus.ANOMALIES_FOUND
                        ? WINDOW_RESULT_TROUBLED : WINDOW_RESULT_CLEAN;
                logSourceRegistry.recordWindowResult(subData, subOutcome,
                        updated.getFindings(), updated.getExecutedAtMillis(), flow.getName());
            }

            // Report all completed sub-window executions to Loki and capture payload for UI
            String lokiPayload = lokiReporter.reportExecution(updated);
            if (lokiPayload != null) {
                FlowExecution withLoki = updated.toBuilder().lokiPayload(lokiPayload).build();
                storeExecution(flow.getName(), withLoki);
                notifyListeners(withLoki);
            }

            onLlmSuccess(flow);
            return true;

        } catch (Exception e) {
            long llmDuration = System.currentTimeMillis() - llmStart;
            String errorMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();

            if (isContextWindowExceeded(errorMsg) && subData.size() > 1 && currentWindowSec > MIN_WINDOW_SECONDS) {
                return splitAndRetrySubWindow(flow, subExecution, subData, subFrom, subTo, currentWindowSec, llmDuration);
            } else {
                log.error("Flow '{}': sub-window LLM call failed (non-recoverable): {}", flow.getName(), errorMsg);
                FlowExecution errExecution = subExecution.toBuilder()
                        .status(FlowExecution.ExecutionStatus.ERROR)
                        .errorMessage(errorMsg)
                        .errorType(e.getClass().getName())
                        .llmDurationMs(llmDuration)
                        .build();
                storeExecution(flow.getName(), errExecution);
                notifyListeners(errExecution);
                return false;
            }
        }
    }

    private boolean splitAndRetrySubWindow(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution subExecution,
            List<MonitoringEntry> subData,
            String subFrom, String subTo,
            long currentWindowSec, long llmDuration) {
        long newWindowSec = Math.max(MIN_WINDOW_SECONDS, currentWindowSec / 2);
        log.warn("Flow '{}': sub-window still too large ({}s). Shrinking to {}s.",
                flow.getName(), currentWindowSec, newWindowSec);
        effectiveWindowSeconds.get(flow.getName()).set(newWindowSec);
        consecutiveSuccesses.get(flow.getName()).set(0);

        FlowExecution splitErr = subExecution.toBuilder()
                .status(FlowExecution.ExecutionStatus.ERROR)
                .errorMessage("Context window exceeded – splitting further into " + newWindowSec + "s sub-windows.")
                .llmDurationMs(llmDuration)
                .build();
        storeExecution(flow.getName(), splitErr);
        notifyListeners(splitErr);

        int mid = subData.size() / 2;
        List<MonitoringEntry> firstHalf  = subData.subList(0, mid);
        List<MonitoringEntry> secondHalf = subData.subList(mid, subData.size());

        Instant subOrigFrom = Instant.parse(subFrom.replace("Z", "") + "Z");
        Instant subOrigTo   = Instant.parse(subTo.replace("Z", "") + "Z");
        long totalSec = subOrigTo.getEpochSecond() - subOrigFrom.getEpochSecond();
        long halfSec  = Math.max(1, totalSec / 2);

        boolean ok1 = false;
        boolean ok2 = false;

        if (!firstHalf.isEmpty()) {
            String f1From = ISO_FMT.format(subOrigFrom);
            String f1To   = ISO_FMT.format(subOrigFrom.plusSeconds(halfSec));
            FlowExecution sub1 = buildSubExecution(flow, f1From, f1To, firstHalf.size(), newWindowSec);
            storeExecution(flow.getName(), sub1);
            notifyListeners(sub1);
            ok1 = retrySubWindow(flow, sub1, firstHalf, f1From, f1To, newWindowSec);
        }

        if (!secondHalf.isEmpty()) {
            String f2From = ISO_FMT.format(subOrigFrom.plusSeconds(halfSec));
            String f2To   = ISO_FMT.format(subOrigTo);
            FlowExecution sub2 = buildSubExecution(flow, f2From, f2To, secondHalf.size(), newWindowSec);
            storeExecution(flow.getName(), sub2);
            notifyListeners(sub2);
            ok2 = retrySubWindow(flow, sub2, secondHalf, f2From, f2To, newWindowSec);
        }

        return ok1 || ok2;
    }

    /** Build a sub-execution record in PENDING state. */
    private FlowExecution buildSubExecution(
            AgentFlowProperties.FlowConfig flow,
            String windowFrom,
            String windowTo,
            int dataCount,
            long effectiveWindowSec) {
        Instant now = Instant.now();
        AgentFlowProperties.DataSource dataSource = flow.getSource() != null
                ? flow.getSource() : AgentFlowProperties.DataSource.LOKI;
        return FlowExecution.builder()
                .id(UUID.randomUUID().toString())
                .flowName(flow.getName())
                .flowDescription(flow.getDescription())
                .source(dataSource.name())
                .windowFrom(windowFrom)
                .windowTo(windowTo)
                .executedAt(ISO_FMT.format(now))
                .executedAtMillis(now.toEpochMilli())
                .logLineCount(dataCount)
                .effectiveWindowSeconds(effectiveWindowSec)
                .configuredWindowSeconds(flow.getWindowMinutes() * 60L)
                .status(FlowExecution.ExecutionStatus.PENDING)
                .lokiSeverity(flow.getLokiSeverity() != null ? flow.getLokiSeverity() : DEFAULT_LOKI_SEVERITY)
                .lokiMessage(flow.getLokiMessage() != null && !flow.getLokiMessage().isBlank() ? flow.getLokiMessage().trim() : null)
                .build();
    }

    /**
     * Called after a successful LLM call. Increments the success counter and,
     * after {@value #SUCCESSES_BEFORE_EXPAND} consecutive successes, expands the
     * effective window by 50% (capped at the configured maximum).
     */
    private void onLlmSuccess(AgentFlowProperties.FlowConfig flow) {
        long configuredWindowSec = flow.getWindowMinutes() * 60L;
        long currentEffective = effectiveWindowSeconds.get(flow.getName()).get();

        if (currentEffective >= configuredWindowSec) {
            // Already at maximum – reset counter
            consecutiveSuccesses.get(flow.getName()).set(0);
            return;
        }

        long successes = consecutiveSuccesses.get(flow.getName()).incrementAndGet();
        if (successes >= SUCCESSES_BEFORE_EXPAND) {
            long expanded = Math.min(configuredWindowSec, currentEffective + Math.max(30, currentEffective / 2));
            effectiveWindowSeconds.get(flow.getName()).set(expanded);
            consecutiveSuccesses.get(flow.getName()).set(0);
            log.info("Flow '{}': {} consecutive successes – expanding effective window {}s → {}s (max={}s)",
                    flow.getName(), successes, currentEffective, expanded, configuredWindowSec);
        }
    }

    // ── Content builders ──────────────────────────────────────────────────────

    /**
     * Build the log content string to embed in the LLM prompt.
     *
     * <p>Two levels of size control are applied:
     * <ol>
     *   <li>Each individual log message is truncated to {@value #MAX_CHARS_PER_LOG_LINE} chars.</li>
     *   <li>The total accumulated content is capped at {@value #MAX_TOTAL_LOG_CHARS} chars.</li>
     * </ol>
     */
    private String buildLogContent(List<MonitoringEntry> logs) {
        if (logs.isEmpty()) return "(no log entries in this time window)";

        StringBuilder sb = new StringBuilder();
        int droppedLines = 0;

        for (MonitoringEntry e : logs) {
            String msg = e.getMessage();
            // Truncate individual message if it is too long
            if (msg != null && msg.length() > MAX_CHARS_PER_LOG_LINE) {
                msg = msg.substring(0, MAX_CHARS_PER_LOG_LINE) + "…[truncated]";
            }
            String line = "[" + e.getTimestamp() + "] [" + e.getLevel() + "] " + msg;

            // Check total budget
            if (sb.length() + line.length() + 1 > MAX_TOTAL_LOG_CHARS) {
                droppedLines++;
                continue;
            }
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }

        if (droppedLines > 0) {
            sb.append("\n… [").append(droppedLines)
              .append(" additional lines omitted – total size limit reached]");
        }

        log.debug("buildLogContent: {} lines in, {} chars out, {} lines dropped",
                logs.size(), sb.length(), droppedLines);
        return sb.toString();
    }

    /**
     * Build the span content string to embed in the LLM prompt for Tempo-sourced flows.
     *
     * <p>Each entry in {@code spans} is a span-level {@link MonitoringEntry} produced by
     * {@link sk.innovaite.orbit.monitoring.TempoService#fetchSpans} — it already carries
     * the raw span JSON in {@link MonitoringEntry#getSpanJson()}.  No secondary
     * {@code /api/traces/{traceId}} fetch is needed.
     *
     * <p>If a JSON filter is configured it is applied to each span's JSON individually.
     * Spans whose filtered content is effectively empty are skipped.
     *
     * @param spans      span-level entries from the Tempo spss-based search response
     * @param jsonFilter optional comma-separated dot-path glob patterns; blank = full JSON
     */
    private String buildTraceContent(List<MonitoringEntry> spans, String jsonFilter) {
        if (spans.isEmpty()) return "(no spans fetched in this time window)";

        java.util.List<TempoJsonFilter.GlobPattern> filterPatterns = TempoJsonFilter.parsePatterns(jsonFilter);
        boolean filterActive = !filterPatterns.isEmpty();

        StringBuilder sb = new StringBuilder();
        int included = 0;

        for (MonitoringEntry e : spans) {
            SpanMetadata meta = resolveSpanMetadata(e);

            String spanContent = resolveSpanContent(e, filterPatterns, filterActive);
            if (spanContent == null) continue;

            appendSpanToBuilder(sb, meta, spanContent);
            included++;
        }

        log.debug("buildTraceContent: {} spans in, {} included, filter={}, {} chars out",
                spans.size(), included, filterActive ? "active" : "none", sb.length());

        return sb.length() == 0 ? NO_SPAN_CONTENT_SENTINEL : sb.toString();
    }

    private record SpanMetadata(
        String traceId,
        String spanId,
        String service,
        String spanName,
        long durationMs) {}

    private SpanMetadata resolveSpanMetadata(MonitoringEntry e) {
        String traceId  = e.getTraceId()      != null ? e.getTraceId()      : UNKNOWN;
        String spanId   = e.getSpanId()        != null ? e.getSpanId()       : UNKNOWN;
        String service  = e.getLabels()        != null ? e.getLabels().getOrDefault("service", UNKNOWN) : UNKNOWN;
        String spanName = e.getRootSpanName()  != null ? e.getRootSpanName() : UNKNOWN;
        long durationMs = e.getDurationMs()    != null ? e.getDurationMs()   : 0;
        return new SpanMetadata(traceId, spanId, service, spanName, durationMs);
    }

    private String resolveSpanContent(
            MonitoringEntry span,
            java.util.List<TempoJsonFilter.GlobPattern> filterPatterns,
            boolean filterActive) {
        String rawJson = span.getSpanJson();
        if (rawJson == null || rawJson.isBlank()) {
            return buildFallbackSpanSummary(span);
        } else if (filterActive) {
            String filtered = TempoJsonFilter.applyFilter(rawJson, filterPatterns);
            if (isEffectivelyEmpty(filtered)) {
                log.debug("buildTraceContent: skipping span {} – filter produced no content", span.getSpanId());
                return null;
            }
            return filtered;
        } else {
            return rawJson;
        }
    }

    private String buildFallbackSpanSummary(MonitoringEntry e) {
        String traceId = e.getTraceId() != null ? e.getTraceId() : UNKNOWN;
        String spanId = e.getSpanId() != null ? e.getSpanId() : UNKNOWN;
        String service = e.getLabels() != null ? e.getLabels().getOrDefault("service", UNKNOWN) : UNKNOWN;
        String spanName = e.getRootSpanName() != null ? e.getRootSpanName() : UNKNOWN;
        long durationMs = e.getDurationMs() != null ? e.getDurationMs() : 0;
        return "[" + e.getTimestamp() + "] traceId=" + traceId
                + SPAN_ID_PREFIX + spanId
                + " service=" + service
                + " span=" + spanName
                + " duration=" + durationMs + "ms";
    }

    private void appendSpanToBuilder(
            StringBuilder sb, SpanMetadata meta,
            String spanContent) {
        if (sb.length() > 0) sb.append("\n\n");
        sb.append("--- SPAN traceId=").append(meta.traceId())
          .append(SPAN_ID_PREFIX).append(meta.spanId())
          .append(" service=").append(meta.service())
          .append(" name=").append(meta.spanName())
          .append(" duration=").append(meta.durationMs()).append("ms ---\n");
        sb.append(spanContent);
    }

    /**
     * Returns true when a filtered trace JSON string carries no meaningful content —
     * i.e. it is blank, or parses to an empty / all-empty-array JSON structure.
     * Used to skip traces that produced no matching spans after filtering.
     */
    private static boolean isEffectivelyEmpty(String json) {
        if (json == null || json.isBlank()) return true;
        // Fast path: strip whitespace and check for trivially empty JSON
        String trimmed = json.strip();
        if (trimmed.equals("{}") || trimmed.equals("[]") || trimmed.isEmpty()) return true;
        // Heuristic: if the JSON contains no digit or quoted non-whitespace value it is empty.
        // We rely on the fact that any real content (spanId, attribute values, etc.) will
        // contain at least one '"' followed by a non-whitespace character beyond structural chars.
        // A more robust check: try to parse and see if all arrays are empty.
        try {
            com.fasterxml.jackson.databind.JsonNode root =
                    new com.fasterxml.jackson.databind.ObjectMapper().readTree(json);
            return isJsonNodeEffectivelyEmpty(root);
        } catch (Exception e) {
            return false; // parse error → assume non-empty to be safe
        }
    }

    private static boolean isJsonNodeEffectivelyEmpty(com.fasterxml.jackson.databind.JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return true;
        if (node.isObject()) return isObjectNodeEffectivelyEmpty(node);
        if (node.isArray()) return isArrayNodeEffectivelyEmpty(node);
        return false;
    }

    private static boolean isObjectNodeEffectivelyEmpty(com.fasterxml.jackson.databind.JsonNode node) {
        if (node.size() == 0) return true;
        var it = node.fields();
        while (it.hasNext()) {
            if (!isJsonNodeEffectivelyEmpty(it.next().getValue())) return false;
        }
        return true;
    }

    private static boolean isArrayNodeEffectivelyEmpty(com.fasterxml.jackson.databind.JsonNode node) {
        if (node.size() == 0) return true;
        for (com.fasterxml.jackson.databind.JsonNode child : node) {
            if (!isJsonNodeEffectivelyEmpty(child)) return false;
        }
        return true;
    }

    /**
     * Build the metric content string to embed in the LLM prompt for Prometheus-sourced flows.
     * Format: metricName{label="value",...} = numericValue
     */
    private String buildMetricContent(List<MonitoringEntry> metrics) {
        if (metrics.isEmpty()) return "(no metrics fetched in this time window)";

        StringBuilder sb = new StringBuilder();
        for (MonitoringEntry e : metrics) {
            String labels = formatLabels(e.getLabels());
            String line = e.getMetricName()
                    + (labels.isEmpty() ? "" : "{" + labels + "}")
                    + " = " + formatMetricValue(e.getValue());
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    private String formatLabels(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) return "";
        return labels.entrySet().stream()
                .map(e -> e.getKey() + "=\"" + e.getValue() + "\"")
                .collect(Collectors.joining(", "));
    }

    private String formatMetricValue(Double value) {
        if (value == null) return "N/A";
        if (value == Math.floor(value) && !Double.isInfinite(value)) {
            return String.valueOf((long) value.doubleValue());
        }
        return String.format("%.4f", value);
    }

    // ── LLM response parsing ──────────────────────────────────────────────────

    private FlowExecution parseLlmResponse(FlowExecution base, String llmResponse, long llmDurationMs) {
        try {
            String json = extractJson(llmResponse);
            JsonNode root = objectMapper.readTree(json);

            // Handle JSON array response (per-span evaluation from TEMPO flows)
            if (root.isArray()) {
                return parseArrayLlmResponse(base, root, llmDurationMs, llmResponse);
            }

            // Single-object response (LOKI / PROMETHEUS flows)
            String statusStr = root.path(KEY_STATUS).asText(DEFAULT_STATUS_OK);
            FlowExecution.ExecutionStatus status = STATUS_ANOMALIES_FOUND.equalsIgnoreCase(statusStr)
                    ? FlowExecution.ExecutionStatus.ANOMALIES_FOUND
                    : FlowExecution.ExecutionStatus.OK;

            String summary = root.path(KEY_SUMMARY).asText("No summary provided");

            List<FlowExecution.Finding> findings = new ArrayList<>();
            JsonNode findingsNode = root.path(KEY_FINDINGS);
            if (findingsNode.isArray()) {
                for (JsonNode f : findingsNode) {
                    findings.add(FlowExecution.Finding.builder()
                            .severity(f.path(KEY_SEVERITY).asText(DEFAULT_SEVERITY))
                            .description(f.path(KEY_DESCRIPTION).asText(""))
                            .evidence(f.path(KEY_EVIDENCE).asText(null))
                            .build());
                }
            }

            return base.toBuilder()
                    .status(status)
                    .summary(summary)
                    .findings(findings.isEmpty() ? null : findings)
                    .llmDurationMs(llmDurationMs)
                    .llmResponse(llmResponse)
                    .build();

        } catch (Exception e) {
            log.warn("Failed to parse LLM JSON response: {} – raw: {}", e.getMessage(),
                    llmResponse.length() > 200 ? llmResponse.substring(0, 200) + "..." : llmResponse);
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.OK)
                    .summary(llmResponse.length() > 300 ? llmResponse.substring(0, 300) + "..." : llmResponse)
                    .llmDurationMs(llmDurationMs)
                    .llmResponse(llmResponse)
                    .build();
        }
    }

    /**
     * Parse a JSON array LLM response where each element represents a per-span evaluation.
     * Each element has: traceId, spanId, status, summary, findings[].
     * The overall execution status is ANOMALIES_FOUND if any span has anomalies.
     * Also populates {@link FlowExecution#spanResults} for per-span Loki reporting.
     */
    private FlowExecution parseArrayLlmResponse(FlowExecution base, JsonNode array,
                                                 long llmDurationMs, String llmResponse) {
        List<FlowExecution.Finding> allFindings = new ArrayList<>();
        List<FlowExecution.SpanResult> spanResults = new ArrayList<>();
        boolean anyAnomalies = false;
        List<String> summaries = new ArrayList<>();

        for (JsonNode spanResult : array) {
            SpanResultEntry entry = buildSpanResultEntry(spanResult);

            if (entry.anomalous()) {
                anyAnomalies = true;
                if (!entry.summary().isBlank()) summaries.add(entry.summary());
            }

            spanResults.add(FlowExecution.SpanResult.builder()
                    .traceId(entry.traceId())
                    .spanId(entry.spanId())
                    .status(entry.status())
                    .summary(entry.summary())
                    .findings(entry.findings().isEmpty() ? null : entry.findings())
                    .build());

            allFindings.addAll(entry.findings());
        }

        FlowExecution.ExecutionStatus status = anyAnomalies
                ? FlowExecution.ExecutionStatus.ANOMALIES_FOUND
                : FlowExecution.ExecutionStatus.OK;

        String noAnomalySummary = array.size() == 0 ? "No spans evaluated" : "All " + array.size() + " spans OK";
        String overallSummary = summaries.isEmpty()
                ? noAnomalySummary
                : String.join("; ", summaries);

        log.debug("parseLlmResponse (array): {} span results, {} anomalous, {} findings",
                array.size(), summaries.size(), allFindings.size());

        return base.toBuilder()
                .status(status)
                .summary(overallSummary)
                .findings(allFindings.isEmpty() ? null : allFindings)
                .spanResults(spanResults.isEmpty() ? null : spanResults)
                .llmDurationMs(llmDurationMs)
                .llmResponse(llmResponse)
                .build();
    }

    private record SpanResultEntry(
        String traceId,
        String spanId,
        String status,
        String summary,
        List<FlowExecution.Finding> findings,
        boolean anomalous) {}

    private SpanResultEntry buildSpanResultEntry(JsonNode spanResult) {
        String spanTraceId = spanResult.path("traceId").asText(UNKNOWN);
        String spanSpanId  = spanResult.path("spanId").asText(UNKNOWN);
        String statusStr   = spanResult.path(KEY_STATUS).asText(DEFAULT_STATUS_OK);
        String summary     = spanResult.path(KEY_SUMMARY).asText("");

        boolean spanAnomalous = STATUS_ANOMALIES_FOUND.equalsIgnoreCase(statusStr);
        List<FlowExecution.Finding> spanFindings = parseSpanResultFindings(
                spanResult.path(KEY_FINDINGS), spanTraceId, spanSpanId);

        return new SpanResultEntry(spanTraceId, spanSpanId, statusStr, summary, spanFindings, spanAnomalous);
    }

    private List<FlowExecution.Finding> parseSpanResultFindings(
            JsonNode findingsNode, String spanTraceId, String spanSpanId) {
        List<FlowExecution.Finding> spanFindings = new ArrayList<>();
        if (!findingsNode.isArray()) {
            return spanFindings;
        }
        for (JsonNode f : findingsNode) {
            String evidence = f.path(KEY_EVIDENCE).asText(null);
            boolean hasEvidence = evidence != null && !evidence.isBlank();
            String evidenceSuffix = hasEvidence ? " | " + evidence : "";
            String enrichedEvidence = "traceId=" + spanTraceId + SPAN_ID_PREFIX + spanSpanId + evidenceSuffix;
            FlowExecution.Finding finding = FlowExecution.Finding.builder()
                    .severity(f.path(KEY_SEVERITY).asText(DEFAULT_SEVERITY))
                    .description(f.path(KEY_DESCRIPTION).asText(""))
                    .evidence(enrichedEvidence)
                    .build();
            spanFindings.add(finding);
        }
        return spanFindings;
    }

    /**
     * Extract JSON object or array from LLM response that may contain markdown code fences.
     * Supports both {@code {...}} object and {@code [...]} array responses.
     */
    private String extractJson(String response) {
        if (response == null) return "{}";
        String trimmed = response.trim();
        if (trimmed.startsWith("```")) {
            int start = trimmed.indexOf('\n');
            int end = trimmed.lastIndexOf("```");
            if (start >= 0 && end > start) {
                trimmed = trimmed.substring(start + 1, end).trim();
            }
        }
        // Try array first (starts with '[')
        int firstBracket = trimmed.indexOf('[');
        int lastBracket  = trimmed.lastIndexOf(']');
        int firstBrace   = trimmed.indexOf('{');
        int lastBrace    = trimmed.lastIndexOf('}');

        // Pick whichever comes first: '[' or '{'
        if (firstBracket >= 0 && (firstBrace < 0 || firstBracket < firstBrace) && lastBracket > firstBracket) {
            return trimmed.substring(firstBracket, lastBracket + 1);
        }
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            return trimmed.substring(firstBrace, lastBrace + 1);
        }
        return trimmed;
    }

    // ── REGEX flow execution ──────────────────────────────────────────────────

    /**
     * Execute a REGEX-type flow: apply each configured regex pattern to every log line.
     * Matching lines are collected as findings. No LLM call is made.
     *
     * <p>For each pattern, all matching log lines are grouped into a single finding
     * (to avoid flooding the UI with one finding per line). The evidence field contains
     * up to 3 sample matching lines.
     *
     * @param flow         the flow configuration (must have flowType == REGEX)
     * @param base         the PENDING execution record to update
     * @param logs         the fetched log entries
     * @return the completed execution record (OK or ANOMALIES_FOUND)
     */
    private FlowExecution executeRegexFlow(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution base,
            List<MonitoringEntry> logs) {

        List<AgentFlowProperties.RegexPattern> patterns = flow.getRegexPatterns();
        if (patterns == null || patterns.isEmpty()) {
            log.warn("Flow '{}': REGEX flow has no patterns configured – marking as OK", flow.getName());
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.OK)
                    .summary("No regex patterns configured")
                    .findings(null)
                    .build();
        }

        List<FlowExecution.Finding> findings = new ArrayList<>();

        for (AgentFlowProperties.RegexPattern rp : patterns) {
            if (rp.getPattern() == null || rp.getPattern().isBlank()) continue;

            evaluateRegexPattern(flow, rp, logs).ifPresent(findings::add);
        }

        FlowExecution.ExecutionStatus status = findings.isEmpty()
                ? FlowExecution.ExecutionStatus.OK
                : FlowExecution.ExecutionStatus.ANOMALIES_FOUND;

        String summary = findings.isEmpty()
                ? "No regex patterns matched in " + logs.size() + " log lines"
                : findings.size() + " pattern(s) matched in " + logs.size() + " log lines";

        return base.toBuilder()
                .status(status)
                .summary(summary)
                .findings(findings.isEmpty() ? null : findings)
                .build();
    }

    private Optional<FlowExecution.Finding> evaluateRegexPattern(
            AgentFlowProperties.FlowConfig flow,
            AgentFlowProperties.RegexPattern rp,
            List<MonitoringEntry> logs) {
        Pattern compiled;
        try {
            compiled = Pattern.compile(rp.getPattern(), Pattern.CASE_INSENSITIVE);
        } catch (Exception e) {
            log.warn("Flow '{}': invalid regex pattern '{}': {}", flow.getName(), rp.getPattern(), e.getMessage());
            return Optional.of(FlowExecution.Finding.builder()
                    .severity("low")
                    .description("Invalid regex pattern '" + rp.getName() + "': " + e.getMessage())
                    .evidence(rp.getPattern())
                    .build());
        }

        List<String> matchingLines = collectMatchingLines(compiled, logs);
        if (matchingLines.isEmpty()) {
            return Optional.empty();
        }

        String evidence = matchingLines.stream()
                .limit(3)
                .collect(Collectors.joining("\n"));
        String description = rp.getDescription() != null && !rp.getDescription().isBlank()
                ? rp.getDescription()
                : "Pattern '" + rp.getName() + "' matched " + matchingLines.size() + " log line(s)";

        log.info("Flow '{}': pattern '{}' matched {} lines",
                flow.getName(), rp.getName(), matchingLines.size());

        return Optional.of(FlowExecution.Finding.builder()
                .severity(rp.getSeverity() != null ? rp.getSeverity() : "high")
                .description(description + " (" + matchingLines.size() + " match(es))")
                .evidence(evidence)
                .build());
    }

    private List<String> collectMatchingLines(Pattern compiled, List<MonitoringEntry> logs) {
        List<String> matchingLines = new ArrayList<>();
        for (MonitoringEntry entry : logs) {
            String msg = entry.getMessage();
            if (msg == null) continue;
            Matcher matcher = compiled.matcher(msg);
            if (matcher.find()) {
                String line = "[" + entry.getTimestamp() + "] " + msg;
                if (line.length() > 200) line = line.substring(0, 200) + "…";
                matchingLines.add(line);
            }
        }
        return matchingLines;
    }

    // ── Judgment flow execution ───────────────────────────────────────────────

    /**
     * Execute a JUDGING-type flow: perform judgment analysis on LLM logs.
     * This involves:
     * 1. Fetching judgment logs from the LLM log database
     * 2. For each log, extracting the original request and calling judgment model with it
     * 3. Collecting judgment model responses and comparing with original responses
     * 4. Building a comparison prompt to assess semantic similarity
     *
     * @param flow         the flow configuration (must have flowType == JUDGING)
     * @param base         the PENDING execution record to update
     * @param judgmentLogs the judgment log entries to process
     * @return the completed execution record (OK or ANOMALIES_FOUND)
     */
    private FlowExecution executeJudgingFlow(
            AgentFlowProperties.FlowConfig flow,
            FlowExecution base,
            List<sk.innovaite.orbit.entity.LlmLogEntity> judgmentLogs) {

        log.info("Flow '{}': Judgment analysis - {} logs processed", flow.getName(), judgmentLogs.size());
        
        String verifierModel = flow.getVerifierModel();
        if (verifierModel == null || verifierModel.trim().isEmpty()) {
            log.error("Flow '{}': Verifier model not configured", flow.getName());
            return base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.ERROR)
                    .summary("Verifier model not configured")
                    .errorMessage("Verifier model not configured in flow definition")
                    .build();
        }
        
        String verifierModelUsed = llmService.resolveModelForFlow(verifierModel);
        log.info("Flow '{}': Using verifier model '{}'", flow.getName(), verifierModelUsed);
        
        log.info("Flow '{}': Processing {} judgment logs with individual LLM calls", flow.getName(), judgmentLogs.size());

        List<FlowExecution.JudgmentLogResult> logResults = new ArrayList<>();
        int total = judgmentLogs.size();

        for (int i = 0; i < total; i++) {
            final int entryIndex = i;
            // Push an IN_PROGRESS update so the user can see which entry is being processed.
            FlowExecution progressExec = base.toBuilder()
                    .status(FlowExecution.ExecutionStatus.IN_PROGRESS)
                    .currentStep(entryIndex + 1)
                    .totalSteps(total)
                    .summary(String.format("Processing entry %d of %d…", entryIndex + 1, total))
                    .build();
            storeExecution(flow.getName(), progressExec);
            notifyListeners(progressExec);

            // Callback that pushes retry/error messages to the UI via SSE.
            LlmService.StatusUpdateCallback retryCallback = msg -> {
                FlowExecution retryExec = progressExec.toBuilder()
                        .retryInfo(msg)
                        .build();
                storeExecution(flow.getName(), retryExec);
                notifyListeners(retryExec);
            };

            sk.innovaite.orbit.entity.LlmLogEntity logEntry = judgmentLogs.get(entryIndex);
            FlowExecution.JudgmentLogResult result = processJudgmentLogEntry(flow, logEntry, verifierModelUsed, entryIndex, total, retryCallback);
            logResults.add(result);
        }

        List<Double> similarityPercentages = logResults.stream()
                .map(r -> r.getSimilarityPercentage())
                .collect(java.util.stream.Collectors.toList());

        int okCount = (int) similarityPercentages.stream().filter(s -> s >= 95).count();
        int failureCount = similarityPercentages.size() - okCount;

        log.info("Flow '{}': Judgment results - {} OK, {} FAILURE out of {} logs",
                 flow.getName(), okCount, failureCount, judgmentLogs.size());

        FlowExecution.ExecutionStatus finalStatus = failureCount > 0
                ? FlowExecution.ExecutionStatus.ANOMALIES_FOUND
                : FlowExecution.ExecutionStatus.OK;

        String similaritySummary = similarityPercentages.stream()
                .map(s -> String.valueOf((int) s.doubleValue()))
                .collect(java.util.stream.Collectors.joining(", "));

        return base.toBuilder()
                .status(finalStatus)
                .summary(String.format("Judgment complete: %d OK, %d FAILURE out of %d logs (similarities: %s)",
                        okCount, failureCount, judgmentLogs.size(), similaritySummary))
                .judgmentLogResults(logResults)
                .build();
    }

    private FlowExecution.JudgmentLogResult processJudgmentLogEntry(
            AgentFlowProperties.FlowConfig flow,
            sk.innovaite.orbit.entity.LlmLogEntity logEntry,
            String verifierModelUsed,
            int index, int total,
            LlmService.StatusUpdateCallback retryCallback) {
        String originalRequest = extractOriginalRequest(logEntry);
        String originalResponse = extractOriginalResponse(logEntry);

        String verifierPrompt = buildVerifierPrompt(flow, originalRequest);
        log.info("Flow '{}': Verifier model call {} of {}", flow.getName(), index+1, total);
        log.info("Flow '{}': Original request length: {} chars", flow.getName(), originalRequest.length());
        String verifierResponse = callVerifierModel(flow, verifierPrompt, verifierModelUsed, index, retryCallback);

        JudgmentResult jmt = resolveJudgmentMode(flow).equals("JS")
                ? runJsJudgmentBranch(flow, originalResponse, verifierResponse, index, total)
                : runLlmJudgmentBranch(flow, originalRequest, originalResponse, verifierResponse, verifierModelUsed, index, retryCallback);

        String judgment = jmt.similarity() >= 95 ? JUDGMENT_OK : JUDGMENT_FAILURE;

        return FlowExecution.JudgmentLogResult.builder()
                .label("Log " + (index + 1))
                .originalModel(logEntry.getModel())
                .verifierPrompt(verifierPrompt)
                .verifierResponse(verifierResponse)
                .judgmentPrompt(jmt.judgmentPrompt())
                .judgmentResponse(jmt.judgmentResponse())
                .similarityPercentage(jmt.similarity())
                .judgment(judgment)
                .build();
    }

    // ── Value holder for the result of either judgment branch ─────────────────────
    private record JudgmentResult(double similarity, String judgmentPrompt, String judgmentResponse) {}

    // ── Mode resolution ─────────────────────────────────────────────────────────
    private String resolveJudgmentMode(AgentFlowProperties.FlowConfig flow) {
        return flow.getJudgmentMode() != null ? flow.getJudgmentMode().toUpperCase() : "LLM";
    }

    // ── JS judgment branch ────────────────────────────────────────────────────────
    private JudgmentResult runJsJudgmentBranch(
            AgentFlowProperties.FlowConfig flow,
            String originalResponse,
            String verifierResponse,
            int index, int total) {

        log.info("Flow '{}': JS judgment for entry {} of {}", flow.getName(), index + 1, total);
        Map<String, Object> jsResult = runJsComparison(
                flow.getJudgmentScript(),
                originalResponse != null ? originalResponse : "",
                verifierResponse != null ? verifierResponse : "");

        Object simObj = jsResult.get(KEY_SIMILARITY);
        double similarity = simObj instanceof Number ? ((Number) simObj).doubleValue() : 0.0;

        Object summaryObj = jsResult.get(KEY_SUMMARY);
        Object errorObj = jsResult.get(KEY_ERROR);
        // Refactored: replaced nested ternary with explicit if/else for clarity (java:S3358)
        String judgmentResponse;
        if (errorObj != null) {
            judgmentResponse = ERROR_PREFIX + errorObj;
        } else if (summaryObj != null) {
            judgmentResponse = summaryObj.toString();
        } else {
            judgmentResponse = "";
        }

        return new JudgmentResult(similarity, null, judgmentResponse);
    }

    // ── LLM judgment branch ───────────────────────────────────────────────────────
    private JudgmentResult runLlmJudgmentBranch(
            AgentFlowProperties.FlowConfig flow,
            String originalRequest,
            String originalResponse,
            String verifierResponse,
            String verifierModelUsed,
            int index,
            LlmService.StatusUpdateCallback retryCallback) {

        String judgmentPrompt = buildJudgmentPrompt(flow, originalRequest, originalResponse, verifierResponse, index);
        log.info("Flow '{}': Judgment model call {} of {}", flow.getName(), index + 1);
        log.info("Flow '{}': Judgment prompt length: {} chars", flow.getName(), judgmentPrompt.length());
        String judgmentResponse = callJudgmentModel(flow, judgmentPrompt, verifierModelUsed, index, retryCallback);
        double similarity = extractSimilarityPercentage(
                judgmentResponse != null ? judgmentResponse : "");

        return new JudgmentResult(similarity, judgmentPrompt, judgmentResponse);
    }

    private String extractOriginalRequest(sk.innovaite.orbit.entity.LlmLogEntity logEntry) {
        try {
            Object messages = logEntry.getRequestPayload() != null
                    ? logEntry.getRequestPayload().get("messages")
                    : null;
            return messages != null
                    ? new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(messages)
                    : logEntry.getRequest();
        } catch (Exception e) {
            return logEntry.getRequest();
        }
    }

    private String extractOriginalResponse(sk.innovaite.orbit.entity.LlmLogEntity logEntry) {
        try {
            java.util.List<?> choices = logEntry.getResponsePayload() != null
                    ? (java.util.List<?>) logEntry.getResponsePayload().get("choices")
                    : null;
            if (choices != null && !choices.isEmpty()) {
                java.util.Map<?, ?> choice = (java.util.Map<?, ?>) choices.get(0);
                java.util.Map<?, ?> message = (java.util.Map<?, ?>) choice.get("message");
                return message != null ? (String) message.get("content") : logEntry.getResponse();
            }
            return logEntry.getResponse();
        } catch (Exception e) {
            return logEntry.getResponse();
        }
    }

    private String buildVerifierPrompt(AgentFlowProperties.FlowConfig flow, String originalRequest) {
        String verifierPromptTemplate = flow.getVerifierPrompt() != null && !flow.getVerifierPrompt().isBlank()
                ? flow.getVerifierPrompt()
                : new AgentFlowProperties.FlowConfig().getVerifierPrompt();
        return verifierPromptTemplate.replace("{request}", originalRequest);
    }

    private String buildJudgmentPrompt(AgentFlowProperties.FlowConfig flow, String originalRequest,
            String originalResponse, String verifierResponse, int index) {
        String judgmentPromptTemplate = flow.getJudgmentPrompt() != null && !flow.getJudgmentPrompt().isBlank()
                ? flow.getJudgmentPrompt()
                : new AgentFlowProperties.FlowConfig().getJudgmentPrompt();
        return judgmentPromptTemplate
                .replace("{request}", originalRequest)
                .replace("{originalResponse}", originalResponse != null ? originalResponse : "")
                .replace("{verifierResponse}", verifierResponse != null ? verifierResponse : "")
                .replace("{caseIndex}", String.valueOf(index));
    }

    private String callVerifierModel(AgentFlowProperties.FlowConfig flow, String verifierPrompt,
            String verifierModelUsed, int index, LlmService.StatusUpdateCallback retryCallback) {
        try {
            String response = llmService.sendPromptWithModel(verifierPrompt, verifierModelUsed, retryCallback);
            log.info("Flow '{}': Verifier model response {} received ({} chars)",
                    flow.getName(), index, response.length());
            return response;
        } catch (Exception e) {
            log.error("Flow '{}': Verifier model call failed for test case {}", flow.getName(), index, e);
            return ERROR_PREFIX + e.getMessage();
        }
    }

    private String callJudgmentModel(AgentFlowProperties.FlowConfig flow, String judgmentPrompt,
            String judgmentModelUsed, int index, LlmService.StatusUpdateCallback retryCallback) {
        try {
            String response = llmService.sendPromptWithModel(judgmentPrompt, judgmentModelUsed, retryCallback);
            log.info("Flow '{}': Judgment model response {} received ({} chars)",
                    flow.getName(), index, response.length());
            return response;
        } catch (Exception e) {
            log.error("Flow '{}': Judgment model call failed for test case {}", flow.getName(), index, e);
            return ERROR_PREFIX + e.getMessage();
        }
    }

    /**
     * Run a Rhino JavaScript script for deterministic judgment of two model outputs.
     * <p>
     * Injected scope variables (both are plain JS strings):
     * <ul>
     *   <li>{@code origModelOutput}     – original response text from the LLM log</li>
     *   <li>{@code verifierModelOutput} – verifier model's response text</li>
     * </ul>
     * The script must return a JS object with:
     * <pre>
     * {
     *   similarity_percentage : number   (0-100; >= 95 treated as OK)
     *   judgment              : string   "OK" | "FAILURE"
     *   summary               : string   human-readable one-liner (shown in UI)
     *   findings              : Array    optional [{severity, description, evidence}]
     * }
     * </pre>
     *
     * @return map with keys: similarity_percentage, judgment, summary, findings, error (if any)
     */
    private Map<String, Object> runJsComparison(String script, String origModelOutput, String verifierModelOutput) {
        if (script == null || script.isBlank()) {
            return buildJsComparisonFailure("No judgment script configured", "No judgment script configured");
        }

        try {
            return jsSandbox().execute((cx, scope) -> {
                // Inject origModelOutput as a plain JS string
                ScriptableObject.putProperty(scope, "origModelOutput", origModelOutput);
                // Inject verifierModelOutput as a plain JS string
                ScriptableObject.putProperty(scope, "verifierModelOutput", verifierModelOutput);

                // Wrap in IIFE so top-level `return` works
                String wrappedScript = JS_IIFE_PREFIX + script + JS_IIFE_SUFFIX;
                Object evalResult = cx.evaluateString(scope, wrappedScript, "<judging-js-compare>", 1, null);

                return parseJsComparisonResult(evalResult);
            });
        } catch (Exception e) {
            log.error("JS comparison script evaluation error: {}", e.getMessage());
            return buildJsComparisonFailure("Script evaluation error: " + e.getMessage(), "");
        }
    }

    // ── Result dispatcher ───────────────────────────────────────────────────────
    private Map<String, Object> parseJsComparisonResult(Object evalResult) {
        if (evalResult instanceof NativeObject nativeObj) {
            return extractNativeObjectResult(nativeObj);
        }
        if (evalResult == null) {
            return buildJsComparisonFailure(
                    "Script returned null — must return an object with similarity_percentage, judgment, summary", "");
        }
        return buildJsComparisonFailure("Script must return an object. Got: " + evalResult, "");
    }

    // ── NativeObject field extraction ──────────────────────────────────────────
    private Map<String, Object> extractNativeObjectResult(NativeObject nativeObj) {
        Map<String, Object> result = new LinkedHashMap<>();

        double sim = extractJsSimilarity(nativeObj);
        result.put(KEY_SIMILARITY, sim);
        result.put(KEY_JUDGMENT, extractJsJudgment(nativeObj, sim));
        result.put(KEY_SUMMARY, extractJsStringValue(nativeObj, KEY_SUMMARY));
        result.put(KEY_FINDINGS, extractJsFindings(nativeObj));

        return result;
    }

    // ── similarity_percentage extraction ─────────────────────────────────────────
    private double extractJsSimilarity(NativeObject nativeObj) {
        Object simObj = nativeObj.get(KEY_SIMILARITY, nativeObj);
        if (simObj instanceof Number) {
            return ((Number) simObj).doubleValue();
        }
        if (simObj != null && !JS_UNDEFINED.equals(simObj.toString())) {
            try {
                return Double.parseDouble(simObj.toString());
            } catch (NumberFormatException ignored) {
                log.warn("JS comparison script returned a non-numeric similarity_percentage value: '{}'; defaulting to 0.0", simObj);
            }
        }
        return 0.0;
    }

    // ── judgment extraction ────────────────────────────────────────────────────
    private String extractJsJudgment(NativeObject nativeObj, double sim) {
        String judicStr = extractJsStringValue(nativeObj, KEY_JUDGMENT);
        if (!judicStr.isEmpty()) {
            return judicStr;
        }
        return sim >= 95 ? JUDGMENT_OK : JUDGMENT_FAILURE;
    }

    // ── generic "not-null / not-undefined" string extraction ────────────────────
    private String extractJsStringValue(NativeObject nativeObj, String key) {
        Object val = nativeObj.get(key, nativeObj);
        if (val != null && !JS_UNDEFINED.equals(val.toString())) {
            return val.toString();
        }
        return "";
    }

    // ── findings array extraction ───────────────────────────────────────────────
    private List<Map<String, Object>> extractJsFindings(NativeObject nativeObj) {
        List<Map<String, Object>> findings = new ArrayList<>();
        Object findingsObj = nativeObj.get(KEY_FINDINGS, nativeObj);
        if (!(findingsObj instanceof NativeArray nativeArr)) {
            return findings;
        }
        for (int i = 0; i < (int) nativeArr.getLength(); i++) {
            Object item = nativeArr.get(i, nativeArr);
            if (item instanceof NativeObject findingObj) {
                findings.add(parseRhinoFindingItem(findingObj));
            }
        }
        return findings;
    }

    // ── failure-result builder ─────────────────────────────────────────────────
    private Map<String, Object> buildJsComparisonFailure(String errorMessage, String summary) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put(KEY_ERROR, errorMessage);
        result.put(KEY_SIMILARITY, 0.0);
        result.put(KEY_JUDGMENT, JUDGMENT_FAILURE);
        result.put(KEY_SUMMARY, summary);
        result.put(KEY_FINDINGS, new ArrayList<>());
        return result;
    }


    private double extractSimilarityPercentage(String text) {
        if (text == null || text.isEmpty()) return 0.0;

        Pattern pattern = Pattern.compile("(?i)similarity[_\\s]*percentage\\D*(\\d+)", Pattern.CASE_INSENSITIVE);
        Matcher matcher = pattern.matcher(text);
        if (matcher.find()) {
            try {
                return Double.parseDouble(matcher.group(1));
            } catch (NumberFormatException e) {
                return 0.0;
            }
        }

        pattern = Pattern.compile("\" similarity_percentage \"\\s*:\\s*(\\d+)", Pattern.CASE_INSENSITIVE);
        matcher = pattern.matcher(text);
        if (matcher.find()) {
            try {
                return Double.parseDouble(matcher.group(1));
            } catch (NumberFormatException e) {
                return 0.0;
            }
        }

        return 0.0;
    }

    // ── Storage & notification ────────────────────────────────────────────────

    private void storeExecution(String flowName, FlowExecution execution) {
        Deque<FlowExecution> deque = executionHistory.computeIfAbsent(flowName, k -> new ArrayDeque<>());
        synchronized (deque) {
            deque.removeIf(e -> e.getId().equals(execution.getId()));
            deque.addFirst(execution);
            while (deque.size() > MAX_EXECUTIONS_PER_FLOW) {
                deque.removeLast();
            }
        }
        // Record flow execution metrics (TELEMETRY_STANDARDS.md §"Monitoring / Compliance Components")
        recordFlowExecutionMetrics(execution);
    }

    /**
     * Record Micrometer metrics for a completed flow execution.
     * Follows TELEMETRY_STANDARDS.md naming conventions (no project/service prefix in metric name).
     * Also updates in-memory rolling stats used by the home-screen dashboard.
     */
    private void recordFlowExecutionMetrics(FlowExecution execution) {
        if (execution == null || execution.getStatus() == null) return;

        FlowExecution.ExecutionStatus status = execution.getStatus();
        // Skip PENDING — it's an intermediate state, not a final outcome
        if (status == FlowExecution.ExecutionStatus.PENDING) return;

        // ── In-memory rolling stats (always, no MetricsConfig dependency) ─────
        String flowName = execution.getFlowName();
        long[] counters = flowCounters.computeIfAbsent(flowName, k -> new long[5]);
        synchronized (counters) {
            switch (status) {
                case OK              -> counters[IDX_OK]++;
                case ANOMALIES_FOUND -> {
                    counters[IDX_ANOMALY]++;
                    counters[IDX_LOKI]++;   // every ANOMALIES_FOUND results in a Loki push
                }
                case ERROR           -> counters[IDX_ERROR]++;
                case NO_LOGS, EXCLUDED -> counters[IDX_NOLOGS]++;
                default -> { /* PENDING already filtered above */ }
            }
        }

        // Rolling 60-second Loki-push timestamp
        if (status == FlowExecution.ExecutionStatus.ANOMALIES_FOUND) {
            ConcurrentLinkedDeque<Long> ts = lokiTimestamps.computeIfAbsent(flowName, k -> new ConcurrentLinkedDeque<>());
            long nowMs = System.currentTimeMillis();
            ts.addLast(nowMs);
            long cutoff = nowMs - 60_000L;
            while (!ts.isEmpty() && ts.peekFirst() < cutoff) ts.pollFirst();
        }

        // ── Micrometer metrics (optional) ─────────────────────────────────────
        recordMicrometerMetrics(execution, status);
    }

    /**
     * Record optional Micrometer (Prometheus) metrics for a completed flow execution.
     * Does nothing when metricsConfig is not available (avoids circular dep at startup).
     * Follows TELEMETRY_STANDARDS.md naming conventions.
     */
    private void recordMicrometerMetrics(FlowExecution execution,
                                         FlowExecution.ExecutionStatus status) {
        if (metricsConfig == null) return;
        try {
            String statusStr = status.name().toLowerCase();
            metricsConfig.flowExecutionsCounter(statusStr).increment();

            if (status == FlowExecution.ExecutionStatus.ANOMALIES_FOUND) {
                int count = execution.getFindings() != null ? execution.getFindings().size() : 1;
                String source = execution.getSource() != null ? execution.getSource().toLowerCase() : UNKNOWN;
                metricsConfig.anomaliesCounter(source).increment(count);
            }

            if (status == FlowExecution.ExecutionStatus.ERROR) {
                metricsConfig.errorsCounter("flow_error").increment();
            }
        } catch (Exception e) {
            log.debug("Failed to record Micrometer metrics: {}", e.getMessage());
        }
    }

    // ── Public stats API ───────────────────────────────────────────────────────

    /**
     * Return per-flow statistics for all known flows, including flows that have not yet
     * been initialised in the scheduler (returns empty stats for them).
     */
    public List<FlowStats> getFlowStats() {
        long nowMs = System.currentTimeMillis();
        long cutoff = nowMs - 60_000L;

        // Build a name→color lookup from the current live config
        Map<String, String> colorByFlow = new java.util.HashMap<>();
        AgentFlowProperties currentProps = this.props.get();
        if (currentProps != null && currentProps.getFlows() != null) {
            for (AgentFlowProperties.FlowConfig fc : currentProps.getFlows()) {
                if (fc.getColor() != null && !fc.getColor().isBlank()) {
                    colorByFlow.put(fc.getName(), fc.getColor());
                }
            }
        }

        // Merge keys from both executionHistory (may have been removed on reload) and flowCounters
        Set<String> allFlowNames = Stream.concat(
                executionHistory.keySet().stream(),
                flowCounters.keySet().stream()
        ).collect(Collectors.toCollection(LinkedHashSet::new));

        List<FlowStats> result = new ArrayList<>();

        for (String flowName : allFlowNames) {
            // Determine flowType and source from the most recent execution
            String flowType = "LLM";
            String source = "LOKI";
            Deque<FlowExecution> history = executionHistory.get(flowName);
            if (history != null && !history.isEmpty()) {
                FlowExecution latest = history.peekFirst();
                if (latest.getFlowType() != null)  flowType = latest.getFlowType();
                if (latest.getSource() != null)    source   = latest.getSource();
            }

            long[] cnt = flowCounters.getOrDefault(flowName, new long[5]);
            long ok;
            long anomaly;
            long error;
            long noLogs;
            long lokiTotal;
            synchronized (cnt) {
                ok       = cnt[IDX_OK];
                anomaly  = cnt[IDX_ANOMALY];
                error    = cnt[IDX_ERROR];
                noLogs   = cnt[IDX_NOLOGS];
                lokiTotal = cnt[IDX_LOKI];
            }

            // Rolling Loki entries/min — prune then count
            ConcurrentLinkedDeque<Long> ts = lokiTimestamps.getOrDefault(flowName, new ConcurrentLinkedDeque<>());
            while (!ts.isEmpty() && ts.peekFirst() < cutoff) ts.pollFirst();
            double lokiPerMinute = ts.size();

            // Recency from executionHistory (newest first — addFirst ordering)
            long lastExecutedAt = 0;
            long lastAnomalyAt = 0;
            if (history != null && !history.isEmpty()) {
                lastExecutedAt = history.peekFirst().getExecutedAtMillis();
                for (FlowExecution exec : history) {
                    if (exec.getStatus() == FlowExecution.ExecutionStatus.ANOMALIES_FOUND) {
                        lastAnomalyAt = exec.getExecutedAtMillis();
                        break; // first (most recent) ANOMALIES_FOUND found
                    }
                }
            }

            result.add(new FlowStats(
                flowName, flowType, source,
                ok + anomaly + error + noLogs,
                ok, anomaly, error, noLogs,
                lokiTotal, lokiPerMinute,
                lastExecutedAt, lastAnomalyAt,
                colorByFlow.get(flowName)   // null if not configured in agents.yml
            ));
        }

        // Sort: most active first (by total executions desc)
        result.sort(Comparator.comparingLong(FlowStats::totalExecutions).reversed());
        return result;
    }

    private void notifyListeners(FlowExecution execution) {
        for (FlowExecutionListener listener : listeners) {
            try {
                listener.onExecution(execution);
            } catch (Exception e) {
                log.debug("Listener notification failed: {}", e.getMessage());
            }
        }
    }
}
