package sk.innovaite.orbit.agents;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import sk.innovaite.orbit.monitoring.MonitoringEntry;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * In-memory registry that tracks the health of each distinct log-producing service/project
 * observed by the agent flows.
 *
 * <p>As agent flows fetch logs from Loki, they call {@link #observeLogs} to register
 * the log lines and their stream labels. When an agent completes an analysis window,
 * it calls {@link #recordWindowResult} to register the outcome (clean / noisy / troubled).
 *
 * <p>The registry maintains a sliding window of observations per source and computes
 * a vitality score and categorical state on demand via {@link #buildSummary()}.
 *
 * <p>There is no database – all state is in-memory and resets on restart.
 */
@Slf4j
@Component
public class LogSourceRegistry {

    private static final DateTimeFormatter ISO_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    /** Maximum number of observation windows kept per source. */
    private static final int MAX_WINDOWS = 20;

    /**
     * Label keys tried in order to derive the primary source name.
     * "service_name" (OTel resource attribute) is checked first so that apps
     * instrumented with OpenTelemetry (e.g. LiteLLM) are identified correctly.
     * "service" (Ashlin/Grafana convention) is the fallback for non-OTel apps.
     */
    private static final List<String> NAME_LABEL_KEYS =
            List.of("service_name", "service", "job", "app", "container", "namespace", "pod");

    /** Label keys tried in order to derive the secondary context label. */
    private static final List<String> CONTEXT_LABEL_KEYS =
            List.of("environment", "env", "project", "namespace", "cluster", "instance");

    /** Per-source state. */
    private final Map<String, SourceState> sources = new ConcurrentHashMap<>();

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Register a batch of log lines fetched for a given agent flow window.
     * Extracts the distinct services from the stream labels and updates their
     * last-seen timestamp and log-line counts.
     *
     * @param logs the log entries fetched for this window
     * @param flowName the name of the flow that fetched these logs
     */
    public void observeLogs(List<MonitoringEntry> logs, String flowName) {
        if (logs == null || logs.isEmpty()) return;

        // Group by source key (derived from stream labels)
        Map<String, List<MonitoringEntry>> bySource = new LinkedHashMap<>();
        for (MonitoringEntry entry : logs) {
            String key = deriveSourceKey(entry.getLabels());
            bySource.computeIfAbsent(key, k -> new ArrayList<>()).add(entry);
        }

        for (Map.Entry<String, List<MonitoringEntry>> e : bySource.entrySet()) {
            String key = e.getKey();
            List<MonitoringEntry> sourceLogs = e.getValue();

            SourceState state = sources.computeIfAbsent(key, k -> {
                // Capture labels from the first entry for this source
                Map<String, String> labels = sourceLogs.get(0).getLabels();
                return new SourceState(
                        deriveName(labels),
                        deriveContext(labels),
                        labels != null ? new LinkedHashMap<>(labels) : Collections.emptyMap()
                );
            });

            if (flowName != null && !flowName.isBlank()) {
                state.contributingFlows.add(flowName);
            }

            long errorCount = sourceLogs.stream()
                    .filter(l -> l.getLevel() == MonitoringEntry.Level.ERROR)
                    .count();

            state.totalLogLines.addAndGet(sourceLogs.size());
            state.errorLogLines.addAndGet(errorCount);

            // Group error lines by fingerprinted pattern (for noise-pattern classification on the card)
            for (MonitoringEntry entry : sourceLogs) {
                if (entry.getLevel() == MonitoringEntry.Level.ERROR) {
                    String pat = fingerprint(entry.getMessage());
                    state.patternCounts.computeIfAbsent(pat, k -> new AtomicInteger()).incrementAndGet();
                }
            }

            // Update last-seen to the most recent log timestamp
            sourceLogs.stream()
                    .mapToLong(MonitoringEntry::getEpochMillis)
                    .max()
                    .ifPresent(maxMs -> {
                        long current = state.lastSeenAtMillis.get();
                        if (maxMs > current) {
                            state.lastSeenAtMillis.set(maxMs);
                            state.lastSeenAt = ISO_FMT.format(Instant.ofEpochMilli(maxMs));
                        }
                    });
        }
    }

    /**
     * Record the outcome of an agent analysis window for a set of log sources.
     * Called after the LLM or regex engine has produced a result.
     *
     * @param logs     the log entries that were analyzed (used to identify sources)
     * @param outcome  "clean", "noisy", or "troubled"
     * @param findings the findings from the agent (may be null/empty)
     * @param executedAtMillis when the analysis completed
     * @param flowName         name of the agent flow that produced the result
     */
    public void recordWindowResult(
            List<MonitoringEntry> logs,
            String outcome,
            List<FlowExecution.Finding> findings,
            long executedAtMillis,
            String flowName) {

        if (logs == null || logs.isEmpty()) return;

        // Identify which sources were in this window
        Set<String> sourceKeys = logs.stream()
                .map(e -> deriveSourceKey(e.getLabels()))
                .collect(Collectors.toSet());

        String executedAt = ISO_FMT.format(Instant.ofEpochMilli(executedAtMillis));

        String[] meta = resolveWindowMetadata(findings);
        String maxSeverity = meta[0];
        String lastFinding = meta[1];

        for (String key : sourceKeys) {
            SourceState state = sources.get(key);
            if (state == null) continue;
            applyWindowResultToState(state, outcome, executedAt, maxSeverity, lastFinding, flowName);
        }
    }

    /**
     * Build the full {@link EnvironmentHealthSummary} from the current registry state.
     */
    public EnvironmentHealthSummary buildSummary() {
        String now = ISO_FMT.format(Instant.now());
        long nowMs = System.currentTimeMillis();

        List<EnvironmentHealthSummary.LogSourceCard> cards = sources.values().stream()
                .map(s -> buildCard(s, nowMs))
                .sorted(Comparator.comparingInt(EnvironmentHealthSummary.LogSourceCard::getVitality))
                .collect(Collectors.toList());

        long alive    = cards.stream().filter(c -> "ALIVE".equals(c.getState())).count();
        long noisy    = cards.stream().filter(c -> "NOISY".equals(c.getState())).count();
        long troubled = cards.stream().filter(c -> "TROUBLED".equals(c.getState())).count();
        long silent   = cards.stream().filter(c -> "SILENT".equals(c.getState())).count();

        return EnvironmentHealthSummary.builder()
                .sources(cards)
                .computedAt(now)
                .totalSources(cards.size())
                .aliveCount((int) alive)
                .noisyCount((int) noisy)
                .troubledCount((int) troubled)
                .silentCount((int) silent)
                .build();
    }

    // ── Internal ──────────────────────────────────────────────────────────────

    private String[] resolveWindowMetadata(List<FlowExecution.Finding> findings) {
        String maxSeverity = null;
        String lastFinding = null;
        if (findings != null && !findings.isEmpty()) {
            maxSeverity = findings.stream()
                    .map(FlowExecution.Finding::getSeverity)
                    .filter(s -> s != null && !s.isBlank())
                    .min(Comparator.comparingInt(LogSourceRegistry::severityRank))
                    .orElse(null);
            lastFinding = findings.get(0).getDescription();
        }
        return new String[]{maxSeverity, lastFinding};
    }

    private void applyWindowResultToState(
            SourceState state,
            String outcome,
            String executedAt,
            String maxSeverity,
            String lastFinding,
            String flowName) {
        state.totalWindowCount.incrementAndGet();
        if ("noisy".equals(outcome) || "troubled".equals(outcome)) {
            state.anomalyWindowCount.incrementAndGet();
            state.lastAnomalyAt = executedAt;
        }

        if (maxSeverity != null &&
                (state.maxSeverityRecent == null ||
                        severityRank(maxSeverity) < severityRank(state.maxSeverityRecent))) {
            state.maxSeverityRecent = maxSeverity;
        }

        if (lastFinding != null) {
            state.lastFinding = lastFinding;
            state.lastFindingFlow = flowName;
        }

        synchronized (state.trend) {
            state.trend.add(outcome);
            while (state.trend.size() > MAX_WINDOWS) {
                state.trend.remove(0);
            }
        }
    }

    private EnvironmentHealthSummary.LogSourceCard buildCard(SourceState s, long nowMs) {
        long lastSeenMs = s.lastSeenAtMillis.get();
        long ageMs = nowMs - lastSeenMs;

        // Silence threshold: 10 minutes with no logs = silent
        boolean isSilent = lastSeenMs == 0 || ageMs > 10 * 60 * 1000L;

        int total = s.totalWindowCount.get();
        int anomalies = s.anomalyWindowCount.get();
        double anomalyRate = total > 0 ? (double) anomalies / total : 0.0;

        long totalLines = s.totalLogLines.get();
        long errorLines = s.errorLogLines.get();
        double errorRate = totalLines > 0 ? (double) errorLines / totalLines : 0.0;

        // Vitality: start at 100, subtract penalties
        double vitality = 100.0;
        vitality -= Math.min(35.0, anomalyRate * 100.0 * 0.5);
        vitality -= Math.min(35.0, errorRate * 100.0 * 0.7);
        if (isSilent) vitality -= 40.0;
        int vitalityInt = (int) Math.max(0, Math.min(100, Math.round(vitality)));

        // State
        String state;
        if (isSilent) {
            state = "SILENT";
        } else if (errorRate > 0.3 || vitalityInt < 40) {
            state = "TROUBLED";
        } else if (anomalyRate > 0.2 || vitalityInt < 70) {
            state = "NOISY";
        } else {
            state = "ALIVE";
        }

        // State reason (human-readable explanation of why the source is in this state)
        String stateReason;
        if (isSilent) {
            stateReason = "SILENT: no logs in the last 10 minutes";
        } else if ("TROUBLED".equals(state)) {
            StringBuilder r = new StringBuilder();
            if (errorRate > 0.3) {
                r.append("errorRate ").append(String.format("%.2f", errorRate)).append(" > 0.30");
            }
            if (vitalityInt < 40) {
                if (r.length() > 0) r.append("; ");
                r.append("vitality ").append(vitalityInt).append(" < 40");
                if (s.lastFindingFlow != null && !s.lastFindingFlow.isBlank()) {
                    r.append(" (flagged by ").append(s.lastFindingFlow).append(")");
                }
            }
            stateReason = "TROUBLED: " + r;
        } else if ("NOISY".equals(state)) {
            StringBuilder r = new StringBuilder();
            if (anomalyRate > 0.2) {
                r.append("anomalyRate ").append(String.format("%.2f", anomalyRate)).append(" > 0.20");
                if (s.lastFindingFlow != null && !s.lastFindingFlow.isBlank()) {
                    r.append(" (flagged by ").append(s.lastFindingFlow).append(")");
                }
            }
            if (vitalityInt < 70) {
                if (r.length() > 0) r.append("; ");
                r.append("vitality ").append(vitalityInt).append(" < 70");
            }
            stateReason = "NOISY: " + r;
        } else {
            stateReason = "ALIVE: all metrics within normal thresholds";
        }

        // Trend: last ≤10 windows
        List<String> trend;
        synchronized (s.trend) {
            int from = Math.max(0, s.trend.size() - 10);
            trend = new ArrayList<>(s.trend.subList(from, s.trend.size()));
        }

        // Top error pattern — most-frequent fingerprinted error message
        String topPattern = null;
        int topPatternCount = 0;
        boolean topPatternBenign = false;
        if (!s.patternCounts.isEmpty()) {
            Map.Entry<String, AtomicInteger> top = null;
            for (Map.Entry<String, AtomicInteger> e : s.patternCounts.entrySet()) {
                if (top == null || e.getValue().get() > top.getValue().get()) top = e;
            }
            if (top != null) {
                topPattern = top.getKey();
                topPatternCount = top.getValue().get();
                topPatternBenign = isKnownBenign(topPattern);
            }
        }

        return EnvironmentHealthSummary.LogSourceCard.builder()
                .sourceName(s.name)
                .sourceContext(s.context)
                .vitality(vitalityInt)
                .state(state)
                .errorRate(totalLines > 0 ? errorRate : null)
                .anomalyRate(total > 0 ? anomalyRate : null)
                .stateReason(stateReason)
                .trend(trend)
                .lastSeenAt(s.lastSeenAt)
                .lastSeenAtMillis(lastSeenMs)
                .lastAnomalyAt(s.lastAnomalyAt)
                .totalLogLines(totalLines)
                .errorLogLines(errorLines)
                .anomalyWindowCount(anomalies)
                .totalWindowCount(total)
                .lastFinding(s.lastFinding)
                .lastFindingFlow(s.lastFindingFlow)
                .maxSeverityRecent(s.maxSeverityRecent)
                .topPattern(topPattern)
                .topPatternCount(topPatternCount)
                .topPatternBenign(topPatternBenign)
                .labels(s.labels)
                .contributingFlows(new java.util.ArrayList<>(s.contributingFlows))
                .build();
    }

    // ── Pattern fingerprinting ────────────────────────────────────────────────

    /**
     * Normalises an error message to a stable pattern by stripping variable parts
     * (timestamps, numbers, ANSI colour codes, hex addresses).
     * Messages that differ only in variable values collapse to the same fingerprint.
     */
    static String fingerprint(String message) {
        if (message == null) return "(null)";
        String s = message
                .replaceAll("\\u001B\\[[0-9;]*m", "")                              // ANSI colours
                .replaceAll("\\b\\d{4}-\\d{2}-\\d{2}[T ]\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?\\b", "<ts>") // ISO timestamps
                .replaceAll("\\b\\d+\\.\\d+\\b", "<num>")                          // floats
                .replaceAll("\\b\\d+\\b", "<num>")                                  // integers
                .replaceAll("0x[0-9a-fA-F]+", "<hex>")                             // 0x… addresses
                .replaceAll("\\b[0-9a-f]{8,}\\b", "<hex>")                         // bare hex strings
                .trim();
        return s.length() > 120 ? s.substring(0, 120) : s;
    }

    /**
     * Starting allowlist of known-benign error fragments.
     * Extend this list as real patterns are discovered in production.
     */
    private static final List<String> KNOWN_BENIGN_FRAGMENTS = List.of(
            "Mean of empty slice",
            "All-NaN slice",
            "Unsupported upgrade request"
    );

    /** Returns true when the fingerprinted pattern matches a known-benign fragment. */
    private static boolean isKnownBenign(String pattern) {
        if (pattern == null) return false;
        for (String frag : KNOWN_BENIGN_FRAGMENTS) {
            if (pattern.contains(frag)) return true;
        }
        return false;
    }

    // ── Label helpers ─────────────────────────────────────────────────────────

    private String deriveSourceKey(Map<String, String> labels) {
        if (labels == null || labels.isEmpty()) return "_unknown_";
        for (String key : NAME_LABEL_KEYS) {
            String val = labels.get(key);
            if (val != null && !val.isBlank()) return val;
        }
        // Fall back to first label value
        return labels.values().iterator().next();
    }

    private String deriveName(Map<String, String> labels) {
        return deriveSourceKey(labels);
    }

    private String deriveContext(Map<String, String> labels) {
        if (labels == null) return null;
        for (String key : CONTEXT_LABEL_KEYS) {
            String val = labels.get(key);
            if (val != null && !val.isBlank()) return val;
        }
        return null;
    }

    private static int severityRank(String sev) {
        if (sev == null) return 99;
        return switch (sev.toLowerCase()) {
            case "critical" -> 0;
            case "high"     -> 1;
            case "medium"   -> 2;
            case "low"      -> 3;
            default         -> 99;
        };
    }

    // ── Inner state class ─────────────────────────────────────────────────────

    private static class SourceState {
        final String name;
        final String context;
        final Map<String, String> labels;

        final AtomicLong totalLogLines = new AtomicLong(0);
        final AtomicLong errorLogLines = new AtomicLong(0);
        final AtomicLong lastSeenAtMillis = new AtomicLong(0);
        final AtomicInteger totalWindowCount = new AtomicInteger(0);
        final AtomicInteger anomalyWindowCount = new AtomicInteger(0);

        /** Error message fingerprint → occurrence count (for noise-pattern classification). */
        final Map<String, AtomicInteger> patternCounts = new ConcurrentHashMap<>();

        private volatile String lastSeenAt;
        private volatile String lastAnomalyAt;
        private volatile String lastFinding;
        private volatile String lastFindingFlow;
        private volatile String maxSeverityRecent;

        final java.util.Set<String> contributingFlows = java.util.concurrent.ConcurrentHashMap.newKeySet();

        public String getLastSeenAt() {
            return lastSeenAt;
        }

        public String getLastAnomalyAt() {
            return lastAnomalyAt;
        }

        public String getLastFinding() {
            return lastFinding;
        }

        public String getLastFindingFlow() {
            return lastFindingFlow;
        }

        public String getMaxSeverityRecent() {
            return maxSeverityRecent;
        }

        /** Sliding window of outcomes (oldest first). Guarded by synchronized(trend). */
        final List<String> trend = new ArrayList<>();

        SourceState(String name, String context, Map<String, String> labels) {
            this.name = name;
            this.context = context;
            this.labels = labels;
        }
    }
}
