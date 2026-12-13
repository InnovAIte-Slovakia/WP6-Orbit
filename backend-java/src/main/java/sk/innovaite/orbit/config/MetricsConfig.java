// Generated/modified by AI opencode, used model google/claude-sonnet-4-6
package sk.innovaite.orbit.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.ThreadMXBean;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * Micrometer metrics configuration for the four Golden Signals (TELEMETRY_STANDARDS.md).
 *
 * <p>Metric naming follows the standard: {@code <domain>_<metric_name>_<unit>}.
 * The project/service identity is carried in labels, NOT in metric name prefixes:
 * <pre>
 *   http_server_requests_seconds_count{project="orbit", service_name="orbit-backend", service_namespace="orbit", deployment_environment_name="local-dev", ...}
 * </pre>
 *
 * <p>All metrics are exposed at {@code /actuator/prometheus} for Prometheus scraping
 * (preferred in Kubernetes). For local-dev, use Prometheus remote write (see TELEMETRY_LOCAL_DEV.md).
 *
 * <p>Golden Signals (TELEMETRY_STANDARDS.md §"The Four Golden Signals"):
 * <ol>
 *   <li><b>Traffic</b>: {@code http_server_requests_seconds_count} from Spring Boot Actuator
 *       (covers all HTTP routes with method, status, uri, outcome labels).
 *       Historical custom metric {@code requests_total} removed — it only counted SSE poll cycles,
 *       not real HTTP traffic. Use {@code http_server_requests_seconds_count} instead.</li>
 *   <li><b>Latency</b>: {@code http_server_requests_seconds} (auto) provides request duration
 *       for all routes. Historical custom metric {@code request_duration_seconds} was removed
 *       for the same reason (SSE poll cycles only).</li>
 *   <li><b>Errors</b>: {@code errors_total} counter and {@code requests_failed_total}</li>
 *   <li><b>Saturation</b>: {@code thread_pool_active_threads}, {@code thread_pool_queue_depth},
 *       {@code jvm_threads_ratio}, {@code memory_used_bytes}</li>
 * </ol>
 *
 * <p>AI/LLM specific metrics (TELEMETRY_STANDARDS.md §"AI/ML Components"):
 * {@code llm_calls_total}, {@code llm_call_duration_seconds},
 * {@code llm_tokens_input_total}, {@code llm_tokens_generated_total}.
 *
 * <p>Monitoring/Analysis specific metrics:
 * {@code anomalies_detected_total}, {@code analysis_duration_seconds}, {@code sse_polls_total},
 * {@code sse_poll_duration_seconds}.
 */
@Slf4j
@Configuration
public class MetricsConfig {

    // ── Default Tag Values ─────────────────────────────────────────────────────
    private static final String TAG_UNKNOWN = "unknown";
    private static final String TAG_UNKNOWN_MODEL = "unknown";
    private static final String TAG_HEAP = "heap";
    private static final String TAG_NON_HEAP = "non_heap";
    private static final String TAG_JVM           = "jvm";

    // ── Tag Key Names ─────────────────────────────────────────────────────────
    // Standard underscore label names per TELEMETRY_STANDARDS.md — must match
    // the Loki stream labels and OTel resource attributes.
    private static final String TAG_KEY_PROJECT     = "project";
    private static final String TAG_KEY_SERVICE     = "service_name";
    private static final String TAG_KEY_NAMESPACE   = "service_namespace";
    private static final String TAG_KEY_ENVIRONMENT = "deployment_environment_name";
    private static final String TAG_KEY_STATUS      = "status";
    private static final String TAG_KEY_MODEL       = "model";

    // ── Metric Descriptions (used in multiple builder calls) ─────────────────
    private static final String DESC_HTTP_REQUESTS = "Total number of HTTP requests processed";
    private static final String DESC_FAILED_REQUESTS = "Total number of failed HTTP requests";
    private static final String DESC_REQUEST_DURATION = "HTTP request duration in seconds";
    private static final String DESC_ERRORS = "Total errors by type";
    private static final String DESC_LLM_CALLS = "Total LLM API calls";
    private static final String DESC_LLM_DURATION = "LLM API call duration in seconds";
    private static final String DESC_LLM_TOKENS_INPUT = "Total estimated input tokens sent to LLM";
    private static final String DESC_LLM_TOKENS_OUTPUT = "Total estimated output tokens received from LLM";
    private static final String DESC_ANOMALIES = "Total anomalies detected by agent flows";
    private static final String DESC_ANALYSIS_DURATION = "Agent flow analysis duration in seconds";
    private static final String DESC_FLOW_EXECUTIONS = "Total agent flow executions by status";
    private static final String DESC_POOL_ACTIVE  = "Number of threads actively executing tasks";
    private static final String DESC_POOL_QUEUED  = "Number of tasks waiting in the executor queue";

    private final MeterRegistry registry;

    /** Top-level project label — consistent with Loki stream labels and OTel Resource attributes. */
    @Value("${orbit.telemetry.project:orbit}")
    private String project;

    /** Service label — matches the Loki {@code service_name} stream label and OTel {@code service.name}. */
    @Value("${orbit.telemetry.service-name:orbit-backend}")
    private String service;

    /** Logical application namespace label — matches OTel {@code service.namespace}. */
    @Value("${orbit.telemetry.namespace:orbit}")
    private String namespace;

    /** Deployment environment label. */
    @Value("${orbit.telemetry.environment:local-dev}")
    private String environment;

    // ── Golden Signal 1: Traffic ───────────────────────────────────────────────
    // Traffic is now covered by http_server_requests_seconds (auto from Spring Boot Actuator).
    // See class javadoc for rationale.

    /**
     * Total number of failed HTTP requests.
     * Labels: project, service, environment, error_type.
     */
    @Getter
    private Counter requestsFailedTotal;

    // ── Golden Signal 2: Latency ──────────────────────────────────────────────
    // Latency is now covered by http_server_requests_seconds (auto from Spring Boot Actuator).
    // See class javadoc for rationale.

    // ── Golden Signal 3: Errors ───────────────────────────────────────────────

    /**
     * Total errors by type.
     * Labels: project, service, environment, type (http_5xx / timeout / validation / …).
     */
    @Getter
    private Counter errorsTotal;

    // ── Golden Signal 4: Saturation ───────────────────────────────────────────
    // (thread_pool_active_threads, thread_pool_queue_depth, jvm_threads_ratio, memory_used_bytes registered as Gauge below)

    // ── AI/LLM metrics (TELEMETRY_STANDARDS.md §"AI/ML Components") ──────────

    /**
     * Total LLM API calls.
     * Labels: project, service, environment, model, status (success/error).
     */
    @Getter
    private Counter llmCallsTotal;

    /**
     * LLM call duration histogram (seconds).
     * Labels: project, service, environment, model.
     */
    @Getter
    private Timer llmCallDurationSeconds;

    /**
     * Total input tokens sent to the LLM (estimated from prompt character count / 4).
     * Labels: project, service, environment, model.
     */
    @Getter
    private Counter llmTokensInputTotal;

    /**
     * Total output tokens received from the LLM (estimated from response character count / 4).
     * Labels: project, service, environment, model.
     */
    @Getter
    private Counter llmTokensGeneratedTotal;

    // ── Monitoring / Analysis metrics ─────────────────────────────────────────

    /**
     * Total anomalies detected by agent flows.
     * Labels: project, service, environment, type (loki / prometheus / tempo / …).
     */
    @Getter
    private Counter anomaliesDetectedTotal;

    /**
     * Agent flow analysis duration histogram (seconds).
     * Labels: project, service, environment, flow_type (LLM / REGEX / CONDITION / JS / …).
     */
    @Getter
    private Timer analysisDurationSeconds;

    /**
     * Total agent flow executions.
     * Labels: project, service, environment, status (ok / anomalies_found / error / no_logs).
     */
    @Getter
    private Counter flowExecutionsTotal;

    public MetricsConfig(MeterRegistry registry) {
        this.registry = registry;
    }

    @PostConstruct
    public void registerMetrics() {
        // ── Traffic ───────────────────────────────────────────────────────────
        // Traffic is now covered by http_server_requests_seconds (auto from Spring Boot Actuator).
        // See class javadoc for rationale.

        requestsFailedTotal = Counter.builder("requests_failed_total")
                .description(DESC_FAILED_REQUESTS)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("error_type", TAG_UNKNOWN)
                .register(registry);

        // ── Latency ───────────────────────────────────────────────────────────
        // Latency is now covered by http_server_requests_seconds (auto from Spring Boot Actuator).
        // See class javadoc for rationale.

        // ── Errors ────────────────────────────────────────────────────────────
        errorsTotal = Counter.builder("errors_total")
                .description(DESC_ERRORS)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("type", TAG_UNKNOWN)
                .register(registry);

        // ── Saturation (Gauges from JVM MXBeans) ─────────────────────────────
        MemoryMXBean memoryMXBean = ManagementFactory.getMemoryMXBean();
        ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();

        Gauge.builder("memory_used_bytes", memoryMXBean,
                        m -> m.getHeapMemoryUsage().getUsed())
                .description("JVM heap memory used in bytes")
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("type", TAG_HEAP)
                .register(registry);

        Gauge.builder("memory_used_bytes", memoryMXBean,
                        m -> m.getNonHeapMemoryUsage().getUsed())
                .description("JVM non-heap memory used in bytes")
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("type", TAG_NON_HEAP)
                .register(registry);

        Gauge.builder("jvm_threads_ratio", threadMXBean,
                        m -> {
                            int active = m.getThreadCount();
                            int peak   = m.getPeakThreadCount();
                            return peak > 0 ? (double) active / peak : 0.0;
                        })
                .description("JVM thread count relative to peak observed (current / peak). " +
                        "Not executor utilization; use thread_pool_active_threads for worker saturation.")
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("pool", TAG_JVM)
                .register(registry);

// ── JVM Memory Gauge Descriptions ───────────────────────────────────────
        // (kept inline as they are unique per gauge type)

        // ── LLM metrics ───────────────────────────────────────────────────────
        // Lazily registered via factory methods on first use (no placeholder at "unknown").

        // ── Analysis/Monitoring metrics ───────────────────────────────────────
        // Lazily registered via factory methods on first use (no placeholder at "unknown").

        log.info("Micrometer metrics registered: project={}, service_name={}, service_namespace={}, environment={}",
                project, service, namespace, environment);
    }

    // ── Helper factory methods for labelled counters/timers ───────────────────
    // These create new metric instances with specific tag values at call time.
    // Micrometer deduplicates meters with the same name+tags from the registry.

    public Counter requestsFailedCounter(String errorType) {
        return Counter.builder("requests_failed_total")
                .description(DESC_FAILED_REQUESTS)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("error_type", errorType)
                .register(registry);
    }

    public Counter errorsCounter(String type) {
        return Counter.builder("errors_total")
                .description(DESC_ERRORS)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("type", type)
                .register(registry);
    }

    public Counter llmCallsCounter(String model, String status) {
        return Counter.builder("llm_calls_total")
                .description(DESC_LLM_CALLS)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag(TAG_KEY_MODEL, model)
                .tag(TAG_KEY_STATUS, status)
                .register(registry);
    }

    public Timer llmCallTimer(String model) {
        return Timer.builder("llm_call_duration_seconds")
                .description(DESC_LLM_DURATION)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag(TAG_KEY_MODEL, model)
                .publishPercentileHistogram()
                .register(registry);
    }

    public Counter llmTokensInputCounter(String model) {
        return Counter.builder("llm_tokens_input_total")
                .description(DESC_LLM_TOKENS_INPUT)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag(TAG_KEY_MODEL, model)
                .register(registry);
    }

    public Counter llmTokensGeneratedCounter(String model) {
        return Counter.builder("llm_tokens_generated_total")
                .description(DESC_LLM_TOKENS_OUTPUT)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag(TAG_KEY_MODEL, model)
                .register(registry);
    }

    public Counter anomaliesCounter(String type) {
        return Counter.builder("anomalies_detected_total")
                .description(DESC_ANOMALIES)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("type", type)
                .register(registry);
    }

    public Timer analysisTimer(String analysisType) {
        return Timer.builder("analysis_duration_seconds")
                .description(DESC_ANALYSIS_DURATION)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("analysis_type", analysisType)
                .publishPercentileHistogram()
                .register(registry);
    }

    public Counter flowExecutionsCounter(String status) {
        return Counter.builder("flow_executions_total")
                .description(DESC_FLOW_EXECUTIONS)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag(TAG_KEY_STATUS, status)
                .register(registry);
    }

    private static final String DESC_SSE_POLLS = "Total SSE poll cycles per monitoring source";

    public Counter ssePollsCounter(String source) {
        return Counter.builder("sse_polls_total")
                .description(DESC_SSE_POLLS)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("source", source)
                .register(registry);
    }

    private static final String DESC_SSE_POLL_DURATION = "SSE poll cycle duration in seconds";

    public Timer ssePollTimer(String source) {
        return Timer.builder("sse_poll_duration_seconds")
                .description(DESC_SSE_POLL_DURATION)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("source", source)
                .publishPercentileHistogram()
                .register(registry);
    }

    public void registerExecutorGauges(ThreadPoolExecutor executor, String poolName) {
        Gauge.builder("thread_pool_active_threads", executor, ThreadPoolExecutor::getActiveCount)
                .description(DESC_POOL_ACTIVE)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("pool", poolName)
                .register(registry);

        Gauge.builder("thread_pool_queue_depth", executor, e -> e.getQueue().size())
                .description(DESC_POOL_QUEUED)
                .tag(TAG_KEY_PROJECT, project)
                .tag(TAG_KEY_SERVICE, service)
                .tag(TAG_KEY_ENVIRONMENT, environment)
                .tag(TAG_KEY_NAMESPACE, namespace)
                .tag("pool", poolName)
                .register(registry);
    }
}
