package sk.innovaite.orbit.monitoring;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Builder;
import lombok.Data;

import java.time.Instant;
import java.util.Map;

/**
 * Unified data transfer object for a single monitoring entry from any source.
 * Used to stream real-time data from Prometheus, Loki, and Tempo to the frontend.
 */
@Data
@Builder(toBuilder = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class MonitoringEntry {

    public enum Source { PROMETHEUS, LOKI, TEMPO, OPENSEARCH }
    public enum Level { INFO, WARNING, ERROR, DEBUG, TRACE, UNKNOWN }

    /** Which data source produced this entry. */
    private Source source;

    /** ISO-8601 timestamp of the entry. */
    private String timestamp;

    /** Epoch millis – used for client-side sorting and fade-out. */
    private long epochMillis;

    /** Human-readable summary / log line / metric label. */
    private String message;

    /** Severity level (best-effort for metrics/traces). */
    private Level level;

    /** Labels / tags attached to this entry (metric labels, log stream labels, trace tags). */
    private Map<String, String> labels;

    /** Raw numeric value for Prometheus metrics. */
    private Double value;

    /** Metric name for Prometheus entries. */
    private String metricName;

    /** Trace ID for Tempo entries. */
    private String traceId;

    /** Span ID for Tempo span-level entries (populated when using spss-based search). */
    private String spanId;

    /** Root span name for Tempo entries. */
    private String rootSpanName;

    /** Duration in milliseconds for Tempo traces. */
    private Long durationMs;

    /**
     * Raw JSON of a single span as returned by the Tempo /api/search?spss= response
     * (the span object from traces[].spanSets[].spans[]).
     * Populated only for span-level entries; null for trace-summary entries.
     */
    private String spanJson;

    /** Structured JSON fields extracted from Loki log lines. */
    private Map<String, Object> structured;

    // ── Factory helpers ──────────────────────────────────────────────────────

    public static MonitoringEntry ofPrometheus(String metricName, Map<String, String> labels,
                                               double value, Instant ts) {
        return MonitoringEntry.builder()
                .source(Source.PROMETHEUS)
                .metricName(metricName)
                .labels(labels)
                .value(value)
                .timestamp(ts.toString())
                .epochMillis(ts.toEpochMilli())
                .message(metricName + " = " + value)
                .level(Level.INFO)
                .build();
    }

    public static MonitoringEntry ofLoki(String message, String level,
                                         Map<String, String> labels, Instant ts,
                                         Map<String, Object> structured) {
        Level lvl = parseLevel(level);
        return MonitoringEntry.builder()
                .source(Source.LOKI)
                .message(message)
                .level(lvl)
                .labels(labels)
                .timestamp(ts.toString())
                .epochMillis(ts.toEpochMilli())
                .structured(structured)
                .build();
    }

    public static MonitoringEntry ofTempo(String traceId, String rootSpanName,
                                          String rootServiceName, long durationMs, Instant ts) {
        return MonitoringEntry.builder()
                .source(Source.TEMPO)
                .traceId(traceId)
                .rootSpanName(rootSpanName)
                .durationMs(durationMs)
                .timestamp(ts.toString())
                .epochMillis(ts.toEpochMilli())
                .message("Trace: " + rootSpanName + " (" + durationMs + "ms)")
                .level(Level.TRACE)
                .labels(rootServiceName != null ? Map.of("service", rootServiceName) : Map.of())
                .build();
    }

    public static MonitoringEntry ofOpenSearch(String message, String severity,
                                                Map<String, String> labels, Instant ts) {
        return MonitoringEntry.builder()
                .source(Source.OPENSEARCH)
                .message(message)
                .level(parseSyslogSeverity(severity))
                .labels(labels)
                .timestamp(ts.toString())
                .epochMillis(ts.toEpochMilli())
                .build();
    }

    private static Level parseLevel(String raw) {
        if (raw == null) return Level.UNKNOWN;
        return switch (raw.toLowerCase()) {
            case "error", "err", "fatal", "critical" -> Level.ERROR;
            case "warn", "warning" -> Level.WARNING;
            case "debug" -> Level.DEBUG;
            case "trace" -> Level.TRACE;
            default -> Level.INFO;
        };
    }

    private static Level parseSyslogSeverity(String s) {
        if (s == null) return Level.UNKNOWN;
        return switch (s.toLowerCase()) {
            case "emerg", "alert", "crit", "critical", "error", "err" -> Level.ERROR;
            case "warning", "warn" -> Level.WARNING;
            case "notice" -> Level.INFO;
            case "informational", "info" -> Level.INFO;
            case "debug" -> Level.DEBUG;
            default -> Level.UNKNOWN;
        };
    }
}
