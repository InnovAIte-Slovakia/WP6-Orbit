package sk.innovaite.orbit.incident;

import com.fasterxml.jackson.annotation.JsonInclude;
import sk.innovaite.orbit.monitoring.MonitoringEntry;

import java.util.List;

/**
 * A single SSE event emitted during an incident-search pipeline run.
 *
 * <p>The {@link #type} field drives how the frontend renders the event:
 * <ul>
 *   <li>{@code STATUS}   – a progress message (shown in the activity log)</li>
 *   <li>{@code QUERIES}  – the LogQL queries the LLM derived (shown as chips)</li>
 *   <li>{@code LOG_LINES} – the raw Loki log entries retrieved</li>
 *   <li>{@code ANALYSIS} – the final LLM incident report (markdown)</li>
 *   <li>{@code ERROR}    – a terminal error message</li>
 * </ul>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record IncidentEvent(
        Type type,
        String message,
        List<String> queries,
        List<LogLine> logLines,
        String analysis
) {

    public enum Type { STATUS, QUERIES, LOG_LINES, ANALYSIS, ERROR }

    /** Compact log-line representation sent to the frontend. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LogLine(String timestamp, String level, String message, String source) {}

    // ── factory methods ───────────────────────────────────────────────────────

    public static IncidentEvent status(String message) {
        return new IncidentEvent(Type.STATUS, message, null, null, null);
    }

    public static IncidentEvent queries(List<String> queries) {
        return new IncidentEvent(Type.QUERIES, null, queries, null, null);
    }

    public static IncidentEvent logLines(List<MonitoringEntry> entries) {
        List<LogLine> lines = entries.stream()
                .map(e -> new LogLine(
                        e.getTimestamp(),
                        e.getLevel() != null ? e.getLevel().name() : null,
                        truncate(e.getMessage(), 300),
                        e.getSource() != null ? e.getSource().name() : null))
                .toList();
        return new IncidentEvent(Type.LOG_LINES, null, null, lines, null);
    }

    public static IncidentEvent analysis(String markdown) {
        return new IncidentEvent(Type.ANALYSIS, null, null, null, markdown);
    }

    public static IncidentEvent error(String message) {
        return new IncidentEvent(Type.ERROR, message, null, null, null);
    }

    private static String truncate(String s, int max) {
        if (s == null) return null;
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }
}
