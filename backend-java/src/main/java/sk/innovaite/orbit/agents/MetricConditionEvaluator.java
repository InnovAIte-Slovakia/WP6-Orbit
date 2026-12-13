package sk.innovaite.orbit.agents;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import sk.innovaite.orbit.config.AgentFlowProperties;
import sk.innovaite.orbit.monitoring.MonitoringEntry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Evaluates AND/OR metric threshold conditions against a Prometheus metric snapshot.
 *
 * <p>For each {@link AgentFlowProperties.MetricCondition}:
 * <ol>
 *   <li>Finds all {@link MonitoringEntry} objects whose {@code metricName} matches.</li>
 *   <li>Optionally filters by label values (all specified labels must match).</li>
 *   <li>Evaluates: {@code metric_value OPERATOR threshold}.</li>
 *   <li>A condition is MET if ANY matching series satisfies the comparison.</li>
 * </ol>
 *
 * <p>Multiple conditions are combined using the flow's {@link AgentFlowProperties.ConditionLogic}:
 * <ul>
 *   <li>{@code AND} – all conditions must be met to raise a HIT.</li>
 *   <li>{@code OR}  – any single condition being met raises a HIT.</li>
 * </ul>
 */
@Slf4j
@Component
public class MetricConditionEvaluator {

    /**
     * Result of evaluating a set of conditions against a metric snapshot.
     */
    public static class EvaluationResult {
        /** True if the overall condition (AND/OR combination) is met → HIT. */
        public final boolean hit;
        /** Human-readable summary of the evaluation. */
        public final String summary;
        /** Per-condition findings (only conditions that fired are included). */
        public final List<FlowExecution.Finding> findings;
        /**
         * Formatted metric snapshot for Loki logging.
         * On a HIT: contains only the series that satisfied a condition (slim snapshot).
         * On no HIT: contains a brief aggregate summary (total series count per metric name).
         * Never contains the full raw query result to prevent Loki 256 KB line truncation.
         */
        public final String metricSnapshot;

        public EvaluationResult(boolean hit, String summary,
                                List<FlowExecution.Finding> findings,
                                String metricSnapshot) {
            this.hit = hit;
            this.summary = summary;
            this.findings = findings;
            this.metricSnapshot = metricSnapshot;
        }
    }

    /**
     * Evaluate all conditions in the flow config against the provided metric entries.
     *
     * @param flow    the flow configuration (must have flowType == CONDITION)
     * @param metrics the metric snapshot fetched from Prometheus
     * @return evaluation result with hit flag, summary, findings, and metric snapshot text
     */
    public EvaluationResult evaluate(AgentFlowProperties.FlowConfig flow,
                                     List<MonitoringEntry> metrics) {

        List<AgentFlowProperties.MetricCondition> conditions = flow.getConditions();
        AgentFlowProperties.ConditionLogic logic =
                flow.getConditionLogic() != null ? flow.getConditionLogic()
                        : AgentFlowProperties.ConditionLogic.AND;

        if (conditions == null || conditions.isEmpty()) {
            log.warn("Flow '{}': CONDITION flow has no conditions configured – marking as OK",
                    flow.getName());
            return new EvaluationResult(false,
                    "No conditions configured (" + metrics.size() + " metrics fetched)",
                    Collections.emptyList(), buildAggregateSummary(metrics));
        }

        List<FlowExecution.Finding> firedFindings = new ArrayList<>();
        List<String> conditionSummaries = new ArrayList<>();
        List<MonitoringEntry> matchedEntries = new ArrayList<>();

        for (AgentFlowProperties.MetricCondition cond : conditions) {
            processSingleCondition(cond, metrics, flow.getName(), firedFindings, conditionSummaries, matchedEntries);
        }

        // Determine overall HIT based on logic
        boolean hit;
        if (logic == AgentFlowProperties.ConditionLogic.OR) {
            hit = !firedFindings.isEmpty();
        } else {
            // AND: all conditions must fire
            hit = firedFindings.size() == conditions.size();
        }

        String summary = buildSummary(flow, logic, conditions.size(), firedFindings.size(), hit);

        // On a HIT: log only the series that satisfied a condition (slim snapshot).
        // On no HIT: log a compact aggregate summary (series count per metric name) — never
        // the full raw query result, which can be hundreds of KB for broad PromQL selectors.
        String snapshotToLog = hit
                ? buildMatchedSnapshot(matchedEntries)
                : buildAggregateSummary(metrics);

        return new EvaluationResult(hit, summary,
                hit ? firedFindings : Collections.emptyList(),
                snapshotToLog);
    }

    // ── Internal condition check ──────────────────────────────────────────────

    private static class ConditionCheckResult {
        final boolean met;
        final double actualValue;
        final String matchedSeries; // label set of the matching series
        /** The exact MonitoringEntry that satisfied the condition, null when not met. */
        final MonitoringEntry matchedEntry;

        ConditionCheckResult(boolean met, double actualValue, String matchedSeries,
                             MonitoringEntry matchedEntry) {
            this.met = met;
            this.actualValue = actualValue;
            this.matchedSeries = matchedSeries;
            this.matchedEntry = matchedEntry;
        }
    }

    private ConditionCheckResult checkCondition(AgentFlowProperties.MetricCondition cond,
                                                List<MonitoringEntry> metrics) {
        if (cond.getMetric() == null || cond.getMetric().isBlank()) {
            return new ConditionCheckResult(false, Double.NaN, "", null);
        }

        // Find all entries matching the metric name
        List<MonitoringEntry> candidates = metrics.stream()
                .filter(e -> cond.getMetric().equals(e.getMetricName()))
                .collect(Collectors.toList());

        // Apply label filters if specified
        Map<String, String> labelFilter = cond.getLabelFilter();
        if (labelFilter != null && !labelFilter.isEmpty()) {
            candidates = candidates.stream()
                    .filter(e -> matchesLabelFilter(e.getLabels(), labelFilter))
                    .collect(Collectors.toList());
        }

        if (candidates.isEmpty()) {
            log.debug("Condition '{}': no metric series found for '{}' with labels {}",
                    cond.getName(), cond.getMetric(), labelFilter);
            return new ConditionCheckResult(false, Double.NaN, "", null);
        }

        // Check if ANY matching series satisfies the condition
        for (MonitoringEntry entry : candidates) {
            double value = entry.getValue() != null ? entry.getValue() : 0.0;
            if (compare(value, cond.getOperator(), cond.getThreshold())) {
                String seriesLabels = formatLabels(entry.getLabels());
                return new ConditionCheckResult(true, value, seriesLabels, entry);
            }
        }

        // Return the first candidate's value for reporting even if not met
        double firstValue = candidates.get(0).getValue() != null ? candidates.get(0).getValue() : 0.0;
        return new ConditionCheckResult(false, firstValue, formatLabels(candidates.get(0).getLabels()), null);
    }

    private void processSingleCondition(AgentFlowProperties.MetricCondition cond,
                                        List<MonitoringEntry> metrics,
                                        String flowName,
                                        List<FlowExecution.Finding> firedFindings,
                                        List<String> conditionSummaries,
                                        List<MonitoringEntry> matchedEntries) {
        ConditionCheckResult check = checkCondition(cond, metrics);
        conditionSummaries.add(formatConditionSummary(cond, check));

        if (check.met) {
            firedFindings.add(buildFiredFinding(cond, check));
            if (check.matchedEntry != null) {
                matchedEntries.add(check.matchedEntry);
            }
            log.info("Flow '{}': condition '{}' MET – {} {} {} (actual={})",
                    flowName, cond.getName(), cond.getMetric(),
                    cond.getOperator(), cond.getThreshold(), check.actualValue);
        } else {
            log.debug("Flow '{}': condition '{}' NOT met – {} {} {} (actual={})",
                    flowName, cond.getName(), cond.getMetric(),
                    cond.getOperator(), cond.getThreshold(), check.actualValue);
        }
    }

    private FlowExecution.Finding buildFiredFinding(AgentFlowProperties.MetricCondition cond,
                                                    ConditionCheckResult check) {
        String evidence = buildConditionEvidence(cond, check);
        String description = cond.getDescription() != null && !cond.getDescription().isBlank()
                ? cond.getDescription()
                : buildDefaultDescription(cond, check);
        String severity = cond.getSeverity() != null ? cond.getSeverity() : "high";

        return FlowExecution.Finding.builder()
                .severity(severity)
                .description(description)
                .evidence(evidence)
                .build();
    }

    private boolean matchesLabelFilter(Map<String, String> labels, Map<String, String> filter) {
        if (labels == null) return false;
        for (Map.Entry<String, String> f : filter.entrySet()) {
            String actual = labels.get(f.getKey());
            if (!f.getValue().equals(actual)) return false;
        }
        return true;
    }

    private boolean compare(double value, String operator, double threshold) {
        if (operator == null) return false;
        return switch (operator.trim()) {
            case ">"  -> value > threshold;
            case ">=" -> value >= threshold;
            case "<"  -> value < threshold;
            case "<=" -> value <= threshold;
            case "==" -> Double.compare(value, threshold) == 0;
            case "!=" -> Double.compare(value, threshold) != 0;
            default -> {
                log.warn("Unknown operator '{}' – treating as false", operator);
                yield false;
            }
        };
    }

    // ── Formatting helpers ────────────────────────────────────────────────────

    /**
     * Build a slim snapshot containing only the series that triggered a condition.
     * Used for Loki logging on a HIT to avoid unbounded log line sizes.
     * Typically 1–5 lines (one per fired condition) rather than hundreds of series.
     */
    private String buildMatchedSnapshot(List<MonitoringEntry> matchedEntries) {
        if (matchedEntries.isEmpty()) return "(no matched series)";
        StringBuilder sb = new StringBuilder();
        for (MonitoringEntry e : matchedEntries) {
            String labels = formatLabels(e.getLabels());
            String line = e.getMetricName()
                    + (labels.isEmpty() ? "" : "{" + labels + "}")
                    + " = " + formatValue(e.getValue());
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }

    /**
     * Build a compact aggregate summary of all fetched metrics for no-HIT logging.
     * Format: one line per distinct metric name with the total number of series.
     * Replaces the full raw snapshot to prevent Loki 256 KB line-size truncation.
     *
     * <p>Example output:
     * <pre>
     * up: 142 series
     * node_cpu_seconds_total: 568 series
     * </pre>
     */
    private String buildAggregateSummary(List<MonitoringEntry> metrics) {
        if (metrics.isEmpty()) return "(no metrics fetched)";
        Map<String, Long> countByName = new LinkedHashMap<>();
        for (MonitoringEntry e : metrics) {
            countByName.merge(e.getMetricName(), 1L, Long::sum);
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Long> entry : countByName.entrySet()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(entry.getKey()).append(": ").append(entry.getValue()).append(" series");
        }
        return sb.toString();
    }

    /**
     * Build a full formatted metric snapshot (one line per series).
     * Used only for LLM prompt construction — NOT for Loki logging.
     * Callers should apply their own size limit before embedding in prompts.
     */
    public String buildMetricSnapshot(List<MonitoringEntry> metrics) {
        if (metrics.isEmpty()) return "(no metrics fetched)";
        StringBuilder sb = new StringBuilder();
        for (MonitoringEntry e : metrics) {
            String labels = formatLabels(e.getLabels());
            String line = e.getMetricName()
                    + (labels.isEmpty() ? "" : "{" + labels + "}")
                    + " = " + formatValue(e.getValue());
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

    private String formatValue(Double value) {
        if (value == null) return "N/A";
        if (value == Math.floor(value) && !Double.isInfinite(value)) {
            return String.valueOf((long) value.doubleValue());
        }
        return String.format("%.4f", value);
    }

    private String formatConditionSummary(AgentFlowProperties.MetricCondition cond,
                                          ConditionCheckResult check) {
        String status = check.met ? "✓ MET" : "✗ NOT MET";
        return String.format("[%s] %s %s %s (actual: %s)",
                status, cond.getMetric(), cond.getOperator(),
                formatValue(cond.getThreshold()),
                Double.isNaN(check.actualValue) ? "N/A" : formatValue(check.actualValue));
    }

    private String buildConditionEvidence(AgentFlowProperties.MetricCondition cond,
                                          ConditionCheckResult check) {
        StringBuilder sb = new StringBuilder();
        sb.append(cond.getMetric());
        if (!check.matchedSeries.isEmpty()) {
            sb.append("{").append(check.matchedSeries).append("}");
        }
        sb.append(" = ").append(formatValue(check.actualValue));
        sb.append(" (threshold: ").append(cond.getOperator())
          .append(" ").append(formatValue(cond.getThreshold())).append(")");
        return sb.toString();
    }

    private String buildDefaultDescription(AgentFlowProperties.MetricCondition cond,
                                           ConditionCheckResult check) {
        return String.format("Metric '%s' %s %s (actual value: %s)",
                cond.getMetric(), cond.getOperator(),
                formatValue(cond.getThreshold()),
                formatValue(check.actualValue));
    }

    private String buildSummary(AgentFlowProperties.FlowConfig flow,
                                AgentFlowProperties.ConditionLogic logic,
                                int totalConditions, int firedCount, boolean hit) {
        if (hit) {
            return String.format("HIT: %d/%d condition(s) met (%s logic) for flow '%s'",
                    firedCount, totalConditions, logic.name(), flow.getName());
        } else {
            return String.format("No HIT: %d/%d condition(s) met (%s logic) for flow '%s'",
                    firedCount, totalConditions, logic.name(), flow.getName());
        }
    }
}
