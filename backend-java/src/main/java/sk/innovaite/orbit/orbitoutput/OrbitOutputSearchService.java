package sk.innovaite.orbit.orbitoutput;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import sk.innovaite.orbit.incident.IncidentEvent;
import sk.innovaite.orbit.monitoring.LokiService;
import sk.innovaite.orbit.monitoring.MonitoringEntry;
import sk.innovaite.orbit.service.LlmService;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Search pipeline for Orbit Agent outputs stored in Loki.
 *
 * <p>Orbit Agent pushes its own findings to Loki with the stream label
 * {@code service_name="orbit-agent"}.  This service queries those logs
 * with optional filters (flow name, level, status) and then optionally
 * asks the LLM to produce a structured summary of what it found.
 *
 * <h2>Pipeline steps</h2>
 * <ol>
 *   <li><b>Build</b> – construct a targeted LogQL query from the filter criteria.</li>
 *   <li><b>Fetch</b> – execute the query against Loki for the resolved time window.</li>
 *   <li><b>Analyse</b> – (optional, skipped when {@code searchOnly=true}) send the
 *       retrieved log lines to the LLM for a structured report.</li>
 * </ol>
 *
 * <p>Progress events are pushed to the caller via a {@link Consumer<IncidentEvent>}
 * so the HTTP controller can stream them as SSE (reusing the same event model as
 * the Incident Search feature).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrbitOutputSearchService {

    // ── constants ─────────────────────────────────────────────────────────────

    private static final int    MAX_LOG_CHARS  = 150_000;
    private static final int    MAX_LINE_CHARS = 600;
    private static final String ORBIT_SERVICE  = "orbit-agent";

    // ── dependencies ──────────────────────────────────────────────────────────

    private final LokiService lokiService;
    private final LlmService  llmService;

    // ── public API ────────────────────────────────────────────────────────────

    /**
     * Run the orbit-output search pipeline, pushing {@link IncidentEvent}s to
     * {@code sink} as each step completes.
     *
     * <p>When {@code req.searchOnly()} is {@code true} the LLM analysis step
     * is skipped and only the raw log lines are returned.
     *
     * @param req  the search request
     * @param sink consumer that receives progress / result events
     */
    public void search(OrbitOutputSearchRequest req, Consumer<IncidentEvent> sink) {
        try {
            // ── Step 1: resolve time window ───────────────────────────────────
            sink.accept(IncidentEvent.status("🔍 Resolving search window…"));

            Instant to   = parseOrNow(req.toIso());
            Instant from = parseOrMinus48h(req.fromIso(), to);

            sink.accept(IncidentEvent.status(
                    "📅 Search window: " + from + " → " + to));

            // ── Step 2: build LogQL query ─────────────────────────────────────
            String logqlQuery = buildLogqlQuery(req);
            sink.accept(IncidentEvent.status("🔧 LogQL query: " + logqlQuery));
            sink.accept(IncidentEvent.queries(List.of(logqlQuery)));

            // ── Step 3: fetch logs from Loki ──────────────────────────────────
            sink.accept(IncidentEvent.status("📡 Fetching orbit-agent logs from Loki…"));

            List<MonitoringEntry> entries = lokiService.fetchRange(logqlQuery, from, to, req.maxLines());
            sink.accept(IncidentEvent.status("  → " + entries.size() + " log line(s) returned"));

            // De-duplicate by timestamp+message
            entries = dedup(entries);
            sink.accept(IncidentEvent.logLines(entries));
            sink.accept(IncidentEvent.status(
                    "📊 Total unique log lines collected: " + entries.size()));

            // ── Step 4 (optional): LLM analysis ──────────────────────────────
            if (Boolean.TRUE.equals(req.searchOnly())) {
                sink.accept(IncidentEvent.status("✅ Search complete. Use 'LLM Analyze' to run AI analysis."));
                return;
            }

            if (entries.isEmpty()) {
                String noDataMsg = buildNoDataMessage(req, from, to, logqlQuery);
                sink.accept(IncidentEvent.status("⚠️ No orbit-agent log entries found for the given filters and time window."));
                sink.accept(IncidentEvent.analysis(noDataMsg));
                return;
            }

            sink.accept(IncidentEvent.status("🧠 Sending orbit-agent logs to LLM for analysis…"));

            String analysisPrompt = buildAnalysisPrompt(req.description(), buildFilterSummary(req), entries, from, to);
            String analysis = llmService.sendPrompt(analysisPrompt, status ->
                    sink.accept(IncidentEvent.status("LLM: " + status)));

            sink.accept(IncidentEvent.analysis(analysis));
            sink.accept(IncidentEvent.status("✅ Orbit output analysis complete."));

        } catch (Exception e) {
            log.error("Orbit output search failed", e);
            sink.accept(IncidentEvent.error("Orbit output search failed: " + e.getMessage()));
        }
    }

    /**
     * Run only the LLM analysis step on log lines already retrieved by a
     * previous search call.
     *
     * @param req  the analyze request (contains pre-fetched log lines)
     * @param sink consumer that receives progress / result events
     */
    public void analyze(OrbitOutputAnalyzeRequest req, Consumer<IncidentEvent> sink) {
        try {
            List<String> lines = req.logLines() != null ? req.logLines() : List.of();

            if (lines.isEmpty()) {
                sink.accept(IncidentEvent.status("⚠️ No log lines provided for analysis."));
                sink.accept(IncidentEvent.analysis(
                        "No log lines were provided. Please run a search first and then click 'LLM Analyze'."));
                return;
            }

            sink.accept(IncidentEvent.status("🧠 Sending " + lines.size() + " log line(s) to LLM for analysis…"));

            Instant from = parseOrNow(req.fromIso());
            Instant to   = parseOrNow(req.toIso());

            String analysisPrompt = buildAnalysisPromptFromLines(
                    req.description(), req.filterSummary(), lines, from, to);

            String analysis = llmService.sendPrompt(analysisPrompt, status ->
                    sink.accept(IncidentEvent.status("LLM: " + status)));

            sink.accept(IncidentEvent.analysis(analysis));
            sink.accept(IncidentEvent.status("✅ Orbit output analysis complete."));

        } catch (Exception e) {
            log.error("Orbit output analyze failed", e);
            sink.accept(IncidentEvent.error("Orbit output analyze failed: " + e.getMessage()));
        }
    }

    // ── LogQL query builder ───────────────────────────────────────────────────

    /**
     * Build a targeted LogQL query for orbit-agent logs.
     *
     * <p>Always scopes to {@code service_name="orbit-agent"}.
     * Optionally adds:
     * <ul>
     *   <li>{@code flow="<flowName>"} stream label filter</li>
     *   <li>{@code level="<level>"} stream label filter</li>
     *   <li>JSON line filter for {@code status} field</li>
     * </ul>
     */
    private String buildLogqlQuery(OrbitOutputSearchRequest req) {
        StringBuilder sb = new StringBuilder("{service_name=\"").append(ORBIT_SERVICE).append("\"");

        if (hasValue(req.flowName())) {
            sb.append(", flow=\"").append(req.flowName().trim()).append("\"");
        }
        if (hasValue(req.level())) {
            sb.append(", level=\"").append(req.level().trim().toLowerCase()).append("\"");
        }

        sb.append("}");

        // Status is stored in the JSON body – use a line filter
        if (hasValue(req.status())) {
            sb.append(" | json | status=\"").append(req.status().trim().toLowerCase()).append("\"");
        }

        return sb.toString();
    }

    // ── prompt builders ───────────────────────────────────────────────────────

    private String buildAnalysisPrompt(String description,
                                       String filterSummary,
                                       List<MonitoringEntry> entries,
                                       Instant from, Instant to) {
        String logBlock = buildLogBlock(entries);
        return buildPromptBody(description, filterSummary, logBlock, entries.size(), from, to);
    }

    private String buildAnalysisPromptFromLines(String description,
                                                String filterSummary,
                                                List<String> lines,
                                                Instant from, Instant to) {
        StringBuilder sb = new StringBuilder();
        int total = 0;
        for (String line : lines) {
            String truncated = line.length() > MAX_LINE_CHARS ? line.substring(0, MAX_LINE_CHARS) + "…" : line;
            if (total + truncated.length() > MAX_LOG_CHARS) {
                sb.append("\n… (truncated – ").append(lines.size()).append(" total lines)");
                break;
            }
            sb.append(truncated).append('\n');
            total += truncated.length();
        }
        return buildPromptBody(description, filterSummary, sb.toString(), lines.size(), from, to);
    }

    private String buildPromptBody(String description,
                                   String filterSummary,
                                   String logBlock,
                                   int lineCount,
                                   Instant from, Instant to) {
        String userContext = hasValue(description)
                ? "\n## User question / context\n" + description.trim() + "\n"
                : "";

        return """
                You are an expert SRE assistant analysing the output logs produced by the
                Orbit Agent – an automated monitoring system that watches Loki logs and
                Prometheus metrics for anomalies.

                Each log entry below is a structured JSON record that Orbit Agent pushed to
                Loki after completing a flow execution.  Key fields:
                - `message`  – human-readable summary (e.g. "Anomalies found in LOKI analysis for flow 'X'")
                - `context.flow`    – the agent flow name
                - `context.status`  – execution status (anomalies_found | ok | error | no_logs)
                - `context.summary` – one-line LLM summary of findings
                - `context.findings[]` – list of findings with severity and description
                - `context.source`  – data source (LOKI | PROMETHEUS | TEMPO | OPENSEARCH)
                - `context.window_from` / `context.window_to` – the analysis window
                - `level` – log level (warn = anomalies, error = execution error, info = ok)
                %s
                ## Applied filters
                %s

                ## Search window
                From: %s
                To:   %s

                ## Retrieved orbit-agent log entries (%d lines)
                %s

                ## Instructions
                Write a structured analysis report with these sections:
                1. **Executive Summary** – what did the Orbit Agent find overall in this period?
                2. **Anomaly Overview** – list each distinct anomaly/finding with severity, affected flow, and first occurrence.
                3. **Most Critical Issues** – highlight the top 3 most severe findings with evidence from the logs.
                4. **Affected Flows** – which agent flows triggered anomalies and how frequently?
                5. **Patterns & Trends** – are there recurring issues, escalating patterns, or correlated failures?
                6. **Recommended Actions** – concrete steps to investigate or resolve the top issues.
                7. **Key Log Evidence** – 3-5 most relevant log entries (with timestamps) supporting your analysis.

                Be concise and technical. Use markdown formatting.
                """.formatted(userContext, filterSummary, from, to, lineCount, logBlock);
    }

    private String buildFilterSummary(OrbitOutputSearchRequest req) {
        List<String> parts = new ArrayList<>();
        parts.add("service_name = orbit-agent");
        if (hasValue(req.flowName())) parts.add("flow = " + req.flowName().trim());
        if (hasValue(req.level()))    parts.add("level = " + req.level().trim());
        if (hasValue(req.status()))   parts.add("status = " + req.status().trim());
        return String.join(", ", parts);
    }

    private String buildNoDataMessage(OrbitOutputSearchRequest req,
                                      Instant from, Instant to,
                                      String query) {
        return "No orbit-agent log entries were found in Loki for the given filters and time window.\n\n" +
               "**Search window:** " + from + " → " + to + "\n\n" +
               "**Applied filters:** " + buildFilterSummary(req) + "\n\n" +
               "**LogQL query used:**\n```\n" + query + "\n```\n\n" +
               "**Possible reasons:**\n" +
               "- The time window does not cover any orbit-agent executions.\n" +
               "- The flow name filter does not match any known flow.\n" +
               "- Orbit Agent has not pushed any logs to Loki yet (check Loki reporter configuration).\n" +
               "- The level/status filter is too restrictive.\n\n" +
               "Try widening the time range or removing filters.";
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private String buildLogBlock(List<MonitoringEntry> entries) {
        StringBuilder sb = new StringBuilder();
        int total = 0;
        for (MonitoringEntry e : entries) {
            String line = "[" + e.getTimestamp() + "] [" + e.getLevel() + "] " + e.getMessage();
            if (line.length() > MAX_LINE_CHARS) {
                line = line.substring(0, MAX_LINE_CHARS) + "…";
            }
            if (total + line.length() > MAX_LOG_CHARS) {
                sb.append("\n… (truncated – ").append(entries.size()).append(" total lines)");
                break;
            }
            sb.append(line).append('\n');
            total += line.length();
        }
        return sb.toString();
    }

    private List<MonitoringEntry> dedup(List<MonitoringEntry> entries) {
        List<MonitoringEntry> result = new ArrayList<>();
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (MonitoringEntry e : entries) {
            String key = e.getTimestamp() + "|" + e.getMessage();
            if (seen.add(key)) result.add(e);
        }
        return result;
    }

    private Instant parseOrNow(String iso) {
        if (iso == null || iso.isBlank()) return Instant.now();
        try {
            return Instant.parse(iso);
        } catch (DateTimeParseException e) {
            log.warn("Could not parse toIso '{}', defaulting to now", iso);
            return Instant.now();
        }
    }

    private Instant parseOrMinus48h(String iso, Instant to) {
        if (iso == null || iso.isBlank()) return to.minusSeconds(48L * 3600);
        try {
            return Instant.parse(iso);
        } catch (DateTimeParseException e) {
            log.warn("Could not parse fromIso '{}', defaulting to 48h before to", iso);
            return to.minusSeconds(48L * 3600);
        }
    }

    private static boolean hasValue(String s) {
        return s != null && !s.isBlank();
    }
}
