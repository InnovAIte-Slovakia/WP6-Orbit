package sk.innovaite.orbit.incident;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import sk.innovaite.orbit.monitoring.LokiService;
import sk.innovaite.orbit.monitoring.MonitoringEntry;
import sk.innovaite.orbit.service.LlmService;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Agentic incident-search pipeline.
 *
 * <h2>Pipeline steps</h2>
 * <ol>
 *   <li><b>Extract</b> – LLM reads the free-text incident description and produces
 *       one or more LogQL queries plus a refined time window.</li>
 *   <li><b>Fetch</b> – Each LogQL query is executed against Loki for the resolved
 *       time window.</li>
 *   <li><b>Analyse</b> – LLM receives the raw log lines and the original description
 *       and produces a structured incident report.</li>
 * </ol>
 *
 * <p>Progress events are pushed to the caller via a {@link Consumer<IncidentEvent>}
 * so the HTTP controller can stream them as SSE.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IncidentSearchService {

    // ── constants ─────────────────────────────────────────────────────────────

    private static final int    MAX_LOG_CHARS   = 150_000;
    private static final int    MAX_LINE_CHARS  = 600;
    private static final long   DEFAULT_WINDOW_SECONDS = 48L * 3600;

    // ── dependencies ──────────────────────────────────────────────────────────

    private final LokiService  lokiService;
    private final LlmService   llmService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    // ── public API ────────────────────────────────────────────────────────────

    /**
     * Run the full incident-search pipeline, pushing {@link IncidentEvent}s to
     * {@code sink} as each step completes.
     *
     * @param req  the search request
     * @param sink consumer that receives progress / result events
     */
    public void search(IncidentSearchRequest req, Consumer<IncidentEvent> sink) {
        try {
            // ── Step 1: resolve time window ───────────────────────────────────
            sink.accept(IncidentEvent.status("🔍 Parsing incident description…"));

            Instant to   = parseOrNow(req.toIso());
            Instant from = parseOrMinus48h(req.fromIso(), to);

            sink.accept(IncidentEvent.status(
                    "📅 Search window: " + from + " → " + to));

            // ── Step 2: LLM extracts LogQL queries ────────────────────────────
            sink.accept(IncidentEvent.status("🤖 Asking LLM to extract LogQL queries…"));

            String extractionPrompt = buildExtractionPrompt(req.description(), from, to);
            String extractionResult = llmService.sendPrompt(extractionPrompt, status ->
                    sink.accept(IncidentEvent.status("LLM: " + status)));

            List<String> logqlQueries = parseLogqlQueries(extractionResult);
            sink.accept(IncidentEvent.queries(logqlQueries));

            if (logqlQueries.isEmpty()) {
                sink.accept(IncidentEvent.status(
                        "⚠️ LLM could not derive any LogQL queries from the description. " +
                        "Falling back to broad error search."));
                logqlQueries = List.of("{service_name=~\".+\"} |~ \"(?i)(error|exception|fatal)\"");
            }

            // ── Step 3: fetch logs from Loki ──────────────────────────────────
            sink.accept(IncidentEvent.status(
                    "📡 Fetching logs from Loki (" + logqlQueries.size() + " quer" +
                    (logqlQueries.size() == 1 ? "y" : "ies") + ")…"));

            List<MonitoringEntry> allEntries = new ArrayList<>();
            for (int i = 0; i < logqlQueries.size(); i++) {
                String q = logqlQueries.get(i);
                sink.accept(IncidentEvent.status(
                        "  [" + (i + 1) + "/" + logqlQueries.size() + "] " + q));
                List<MonitoringEntry> entries =
                        lokiService.fetchRange(q, from, to, req.maxLines());
                allEntries.addAll(entries);
                sink.accept(IncidentEvent.status(
                        "  → " + entries.size() + " log line(s) returned"));
            }

            // De-duplicate by timestamp+message
            allEntries = dedup(allEntries);
            sink.accept(IncidentEvent.logLines(allEntries));
            sink.accept(IncidentEvent.status(
                    "📊 Total unique log lines collected: " + allEntries.size()));

            if (allEntries.isEmpty()) {
                sink.accept(IncidentEvent.status(
                        "⚠️ No log lines found in Loki for the given queries and time window."));
                sink.accept(IncidentEvent.analysis(
                        "No matching log entries were found in Loki for the described incident " +
                        "within the window " + from + " → " + to + ".\n\n" +
                        "Possible reasons:\n" +
                        "• The time window does not cover the incident.\n" +
                        "• The service/label names differ from what Loki has indexed.\n" +
                        "• Logs were not shipped to Loki for that service.\n\n" +
                        "Tried queries:\n" + String.join("\n", logqlQueries)));
                return;
            }

            // ── Step 4: LLM analyses the collected logs ───────────────────────
            sink.accept(IncidentEvent.status("🧠 Sending logs to LLM for incident analysis…"));

            String analysisPrompt = buildAnalysisPrompt(req.description(), allEntries, from, to);
            String analysis = llmService.sendPrompt(analysisPrompt, status ->
                    sink.accept(IncidentEvent.status("LLM: " + status)));

            sink.accept(IncidentEvent.analysis(analysis));
            sink.accept(IncidentEvent.status("✅ Incident analysis complete."));

        } catch (Exception e) {
            log.error("Incident search failed", e);
            sink.accept(IncidentEvent.error("Incident search failed: " + e.getMessage()));
        }
    }

    // ── prompt builders ───────────────────────────────────────────────────────

    private String buildExtractionPrompt(String description, Instant from, Instant to) {
        return """
                You are an expert SRE assistant integrated with Grafana Loki.
                Your task is to read an incident description and produce LogQL queries
                that will find the relevant log entries in Loki.

                ## Incident description
                %s

                ## Search window
                From: %s
                To:   %s

                ## Instructions
                1. Identify the service names, error messages, exception types, or keywords
                   mentioned or implied in the description.
                2. Produce between 1 and 5 LogQL queries that together cover the incident.
                   - Use label matchers like {service_name="litellm"} or {service_name=~"litellm.*"}
                   - Add line filters like |~ "(?i)(error|exception)" when appropriate
                   - Keep queries broad enough to catch the relevant logs
                3. Output ONLY a JSON object in this exact format (no markdown fences, no extra text):
                   {"queries":["<logql1>","<logql2>"]}

                Output the JSON object now:
                """.formatted(description, from, to);
    }

    private String buildAnalysisPrompt(String description,
                                       List<MonitoringEntry> entries,
                                       Instant from, Instant to) {
        String logBlock = buildLogBlock(entries);
        return """
                You are an expert SRE assistant. A colleague has reported an incident and you
                have retrieved the relevant log entries from Loki. Analyse them and produce a
                clear, structured incident report.

                ## Original incident description
                %s

                ## Search window
                From: %s
                To:   %s

                ## Retrieved log entries (%d lines)
                %s

                ## Instructions
                Write a structured incident report with these sections:
                1. **Summary** – one-paragraph executive summary of what happened.
                2. **Root Cause** – the technical root cause based on the logs.
                3. **First Occurrence** – exact timestamp and log line of the first occurrence.
                4. **Frequency / Pattern** – how often does it repeat and what triggers it.
                5. **Affected Components** – services, jobs, or DB tables involved.
                6. **Recommended Fix** – concrete actionable steps to resolve the issue.
                7. **Key Log Evidence** – 3-5 most relevant log lines (with timestamps) that
                   support your analysis.

                Be concise and technical. Use markdown formatting.
                """.formatted(description, from, to, entries.size(), logBlock);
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

    /**
     * Parse the LLM extraction response.  Tries strict JSON first, then falls
     * back to regex scanning for anything that looks like a LogQL query.
     */
    private List<String> parseLogqlQueries(String llmResponse) {
        if (llmResponse == null || llmResponse.isBlank()) return List.of();

        // 1. Try JSON parse
        try {
            // Strip markdown fences if present
            String json = llmResponse.trim();
            int start = json.indexOf('{');
            int end   = json.lastIndexOf('}');
            if (start >= 0 && end > start) {
                json = json.substring(start, end + 1);
            }
            JsonNode root = objectMapper.readTree(json);
            JsonNode arr  = root.path("queries");
            if (arr.isArray() && !arr.isEmpty()) {
                List<String> result = new ArrayList<>();
                arr.forEach(n -> {
                    String q = n.asText("").trim();
                    if (!q.isBlank()) result.add(q);
                });
                if (!result.isEmpty()) return result;
            }
        } catch (Exception ignored) {
            log.debug("JSON parse of LLM extraction failed, falling back to regex");
        }

        // 2. Regex fallback – find anything that starts with { and contains a label selector
        List<String> result = new ArrayList<>();
        Pattern p = Pattern.compile("\\{[^}]+}[^\"\\n]*");
        Matcher m = p.matcher(llmResponse);
        while (m.find()) {
            String candidate = m.group().trim();
            if (!candidate.isBlank()) result.add(candidate);
        }
        return result;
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
        if (iso == null || iso.isBlank()) return to.minusSeconds(DEFAULT_WINDOW_SECONDS);
        try {
            return Instant.parse(iso);
        } catch (DateTimeParseException e) {
            log.warn("Could not parse fromIso '{}', defaulting to 48h before to", iso);
            return to.minusSeconds(DEFAULT_WINDOW_SECONDS);
        }
    }
}
