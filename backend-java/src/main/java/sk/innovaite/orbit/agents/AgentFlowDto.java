package sk.innovaite.orbit.agents;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import sk.innovaite.orbit.config.AgentFlowProperties;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Data Transfer Object representing a single agent flow configuration.
 * Used by the UI management REST API.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AgentFlowDto {

    private String name;
    private String description;
    /**
     * Optional display color for this flow in hex format (e.g. "#2cdd2c").
     * Null means the backend will auto-assign a free color from the palette on the next config save.
     */
    private String color;
    private boolean enabled;
    /**
     * Whether this is a test/development flow.
     * When true, the Loki stream label {@code flow_test="true"} is added so monitoring
     * dashboards can filter out test-flow noise with {@code | flow_test != "true"}.
     */
    private boolean test;
    /** Flow type: LLM, REGEX, or CONDITION. */
    private String flowType;
    /** Data source: LOKI, PROMETHEUS, TEMPO, OPENSEARCH, or LLM_LOG. */
    private String source;
    /** LogQL query (used when source == LOKI). */
    private String logQuery;
    /** PromQL query (used when source == PROMETHEUS). */
    private String promqlQuery;
    /**
     * Which Prometheus instance to query when source == PROMETHEUS.
     * "app"   – application Prometheus (monitoring.prometheus).
     * "infra" – infrastructure Prometheus (monitoring.prometheus-infra).
     * Defaults to "app".
     */
    private String prometheusTarget;
    /**
     * TraceQL query for Tempo trace search (used when source == TEMPO).
     * Passed as the {@code q=} parameter to the Tempo search API.
     * Leave blank to fetch all traces within the time window.
     * Example: {@code {resource.service.name="sydafa-generator"}}
     */
    private String tempoQuery;
    /**
     * OpenSearch Query DSL fragment (used when source == OPENSEARCH), e.g. {@code {"match_all":{}}}.
     * Must be valid JSON. Blank means monitoring.opensearch.default-query.
     */
    private String opensearchQuery;
    /**
     * OpenSearch index pattern (used when source == OPENSEARCH), e.g. {@code logs-*-infra}.
     * Blank means monitoring.opensearch.default-index.
     */
    private String opensearchIndex;
    /**
     * Optional comma-separated list of dot-path glob patterns to filter the raw Tempo trace JSON
     * before sending to the LLM (used when source == TEMPO).
     * Leave blank to send the full trace JSON. Example: {@code **.name, **.attributes}
     */
    private String tempoJsonFilter;
    /**
     * Controls which spans are sent to the LLM for TEMPO-sourced flows.
     * ALL_SPANS (default) – every span fetched in the window is sent.
     * RANDOM_SPANS – a random sample of {@link #tempoRandomSpanCount} spans is sent.
     */
    private String tempoSpanMode;
    /**
     * Number of spans to randomly sample when tempoSpanMode == RANDOM_SPANS.
     * Ignored when tempoSpanMode is ALL_SPANS. Defaults to 10.
     */
    private int tempoRandomSpanCount;
    /**
     * Name of the LLM model to use as the verifier model when source == LLM_LOG.
     */
    private String verifierModel;
    /**
     * Name of the LLM model to use for judgment (comparison) when source == LLM_LOG.
     */
    private String judgmentModel;
    /**
     * Judgment mode for JUDGING flows: "LLM" (default) or "JS".
     * "LLM" uses the judgment model + prompt; "JS" uses a deterministic script.
     */
    private String judgmentMode;
    /**
     * JavaScript script used when judgmentMode == "JS".
     * Injected variables: origModelOutput (String), verifierModelOutput (String).
     * Must return { similarity_percentage, judgment, summary, findings }.
     */
    private String judgmentScript;
    /**
     * Number of log entries to judge when source == LLM_LOG.
     */
    private int judgmentLimit;
    /**
     * Prompt template for the verifier model (flowType == JUDGING).
     * Placeholder: {request} – original messages JSON.
     */
    private String verifierPrompt;
    /**
     * Prompt template for the judgment step (flowType == JUDGING).
     * Placeholders: {request}, {originalResponse}, {verifierResponse}, {caseIndex}.
     */
    private String judgmentPrompt;
    private int windowMinutes;
    private int intervalSeconds;
    private int maxLines;
    /** LLM prompt template (used only when flowType == LLM). */
    private String prompt;
    /**
     * Optional LLM model override for this flow (used only when flowType == LLM).
     * When set, this model is used instead of the global active/primary model.
     * Null or blank means "use global active model".
     */
    private String llmModel;
    /**
     * JavaScript script for deterministic analysis (used only when flowType == JS or LLM_LOG_JS).
     * For JS: receives {@code context} variable with filtered Tempo/Loki/Prometheus JSON.
     * For LLM_LOG_JS: receives {@code request} and {@code response} variables (parsed JSON payloads).
     * Must return an object with status, summary, and findings fields.
     */
    private String jsScript;

    /**
     * SQL WHERE clause fragment for LLM_LOG_JS flows (used only when flowType == LLM_LOG_JS).
     * Appended with AND to the base query against orbit_llm_logs.
     * Example: {@code model = 'gemma'} or {@code model LIKE 'gemma%'}
     * Leave blank to fetch all recent records (no additional filter).
     */
    private String sqlQuery;
    /**
     * How many days back to look when querying orbit_llm_logs.
     * Defaults to 7. Applies to all LLM_LOG_JS and JUDGING queries.
     */
    private int sqlLookbackDays;
    /**
     * Optional log-line exclusion rules for LOKI-sourced flows.
     * Each rule silently drops matching log lines before any analysis step.
     * Matched exclusions are recorded on the resulting execution and shown as an
     * 'Exclusion!' badge in the UI.  Only applies when source == LOKI.
     */
    private List<LogExclusionDto> logExclusions;

    /** Regex patterns (used only when flowType == REGEX). */
    private List<RegexPatternDto> regexPatterns;
    /** Metric threshold conditions (used only when flowType == CONDITION). */
    private List<MetricConditionDto> conditions;
    /** Logic to combine conditions: AND or OR (used only when flowType == CONDITION). */
    private String conditionLogic;
    /**
     * Minimum minutes between consecutive Loki pushes for CONDITION flows when the
     * alert fingerprint has not changed (same fault still active).
     * 0 = suppression disabled (every interval pushes).
     * Default: 15.
     */
    private int conditionAlertCooldownMinutes;
    /**
     * Loki log level written when ANOMALIES_FOUND: debug, info, warn, error, critical.
     * Defaults to "warn" when not set.
     */
    private String lokiSeverity;

    /**
     * Custom message written to the Loki log body when ANOMALIES_FOUND.
     * When null or blank the default auto-generated message is used:
     * "Anomalies found in {SOURCE} analysis for flow '{name}'".
     */
    private String lokiMessage;

    /**
     * When true and the LLM returns a JSON array (per-span evaluation from TEMPO flows),
     * one separate Loki log entry is pushed per span result instead of a single aggregated entry.
     * Only effective for TEMPO-sourced LLM flows. Defaults to false.
     */
    private boolean lokiEntryPerSpan;

    /**
     * Optional group name this flow belongs to.
     * Must match the name of a group defined in agents.flow-groups.
     * Null or blank means the flow is ungrouped.
     */
    private String group;

    // ── Nested DTOs ───────────────────────────────────────────────────────────

    /**
     * DTO for a single log-line exclusion rule.
     * Mirrors {@link sk.innovaite.orbit.config.AgentFlowProperties.LogExclusion}.
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LogExclusionDto {
        /** Matching mode: "equals" or "contains" (case-insensitive on parse). */
        private String match;
        /** The literal string to test against the log line message. */
        private String pattern;
        /** Optional human-readable reason / ticket reference for this exclusion. */
        private String reason;

        public static LogExclusionDto from(AgentFlowProperties.LogExclusion ex) {
            return LogExclusionDto.builder()
                    .match(ex.getMatch() != null ? ex.getMatch().name().toLowerCase() : "contains")
                    .pattern(ex.getPattern() != null ? ex.getPattern() : "")
                    .reason(ex.getReason() != null ? ex.getReason() : "")
                    .build();
        }

        public AgentFlowProperties.LogExclusion toLogExclusion() {
            AgentFlowProperties.LogExclusion ex = new AgentFlowProperties.LogExclusion();
            String m = match != null ? match.toLowerCase().trim() : "contains";
            try {
                ex.setMatch(AgentFlowProperties.MatchType.valueOf(m.toUpperCase()));
            } catch (IllegalArgumentException e) {
                ex.setMatch(AgentFlowProperties.MatchType.CONTAINS);
            }
            ex.setPattern(pattern != null ? pattern : "");
            ex.setReason(reason != null ? reason : "");
            return ex;
        }
    }

    /**
     * DTO for a named flow group.
     * Groups are stored in the YAML file under agents.flow-groups.
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FlowGroupDto {
        private String name;
        private String description;
        private String color;

        public static FlowGroupDto from(AgentFlowProperties.FlowGroup g) {
            return FlowGroupDto.builder()
                    .name(g.getName())
                    .description(g.getDescription() != null ? g.getDescription() : "")
                    .color(g.getColor() != null ? g.getColor() : "")
                    .build();
        }

        public AgentFlowProperties.FlowGroup toFlowGroup() {
            AgentFlowProperties.FlowGroup g = new AgentFlowProperties.FlowGroup();
            g.setName(name != null ? name.trim() : "");
            g.setDescription(description != null ? description : "");
            g.setColor(color != null ? color : "");
            return g;
        }
    }

    /** DTO for a single regex pattern. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RegexPatternDto {
        private String name;
        private String pattern;
        private String severity;
        private String description;

        public static RegexPatternDto from(AgentFlowProperties.RegexPattern rp) {
            return RegexPatternDto.builder()
                    .name(rp.getName())
                    .pattern(rp.getPattern())
                    .severity(rp.getSeverity())
                    .description(rp.getDescription())
                    .build();
        }

        public AgentFlowProperties.RegexPattern toRegexPattern() {
            AgentFlowProperties.RegexPattern rp = new AgentFlowProperties.RegexPattern();
            rp.setName(name != null ? name : "unnamed-pattern");
            rp.setPattern(pattern != null ? pattern : "");
            rp.setSeverity(severity != null ? severity : "high");
            rp.setDescription(description != null ? description : "");
            return rp;
        }
    }

    /** DTO for a single metric threshold condition. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MetricConditionDto {
        private String name;
        private String metric;
        private String operator;
        private double threshold;
        private Map<String, String> labelFilter;
        private String severity;
        private String description;

        public static MetricConditionDto from(AgentFlowProperties.MetricCondition mc) {
            return MetricConditionDto.builder()
                    .name(mc.getName())
                    .metric(mc.getMetric())
                    .operator(mc.getOperator())
                    .threshold(mc.getThreshold())
                    .labelFilter(mc.getLabelFilter() != null
                            ? new LinkedHashMap<>(mc.getLabelFilter())
                            : new LinkedHashMap<>())
                    .severity(mc.getSeverity())
                    .description(mc.getDescription())
                    .build();
        }

        public AgentFlowProperties.MetricCondition toMetricCondition() {
            AgentFlowProperties.MetricCondition mc = new AgentFlowProperties.MetricCondition();
            mc.setName(name != null ? name : "unnamed-condition");
            mc.setMetric(metric != null ? metric : "");
            mc.setOperator(operator != null ? operator : ">");
            mc.setThreshold(threshold);
            mc.setLabelFilter(labelFilter != null ? new LinkedHashMap<>(labelFilter) : new LinkedHashMap<>());
            mc.setSeverity(severity != null ? severity : "high");
            mc.setDescription(description != null ? description : "");
            return mc;
        }
    }

    // ── Conversion helpers ────────────────────────────────────────────────────

    /** Convert from domain config object. */
    public static AgentFlowDto from(AgentFlowProperties.FlowConfig cfg) {
        AgentFlowDtoBuilder builder = AgentFlowDto.builder()
                .name(cfg.getName())
                .description(cfg.getDescription())
                .color(cfg.getColor())
                .enabled(cfg.isEnabled())
                .test(cfg.isTest())
                .logQuery(cfg.getLogQuery())
                .promqlQuery(cfg.getPromqlQuery())
                .tempoQuery(cfg.getTempoQuery())
                .opensearchQuery(cfg.getOpensearchQuery() != null ? cfg.getOpensearchQuery() : "")
                .opensearchIndex(cfg.getOpensearchIndex() != null ? cfg.getOpensearchIndex() : "")
                .tempoJsonFilter(cfg.getTempoJsonFilter())
                .windowMinutes(cfg.getWindowMinutes())
                .intervalSeconds(cfg.getIntervalSeconds())
                .maxLines(cfg.getMaxLines())
                .prompt(cfg.getPrompt())
                .llmModel(cfg.getLlmModel())
                .jsScript(cfg.getJsScript())
                .lokiEntryPerSpan(cfg.isLokiEntryPerSpan())
                .conditionAlertCooldownMinutes(cfg.getConditionAlertCooldownMinutes())
                .verifierModel(cfg.getVerifierModel())
                .judgmentModel(cfg.getJudgmentModel())
                .verifierPrompt(cfg.getVerifierPrompt())
                .judgmentPrompt(cfg.getJudgmentPrompt())
                .judgmentScript(cfg.getJudgmentScript())
                .regexPatterns(mapPatterns(cfg))
                .conditions(mapConditions(cfg))
                .logExclusions(mapExclusions(cfg));

        applyFromScalarDefaults(builder, cfg);
        return builder.build();
    }

    private static List<LogExclusionDto> mapExclusions(AgentFlowProperties.FlowConfig cfg) {
        if (cfg.getLogExclusions() == null) {
            return new ArrayList<>();
        }
        return cfg.getLogExclusions().stream()
                .map(LogExclusionDto::from)
                .collect(Collectors.toList());
    }

    private static List<RegexPatternDto> mapPatterns(AgentFlowProperties.FlowConfig cfg) {
        if (cfg.getRegexPatterns() == null) {
            return new ArrayList<>();
        }
        return cfg.getRegexPatterns().stream()
                .map(RegexPatternDto::from)
                .collect(Collectors.toList());
    }

    private static List<MetricConditionDto> mapConditions(AgentFlowProperties.FlowConfig cfg) {
        if (cfg.getConditions() == null) {
            return new ArrayList<>();
        }
        return cfg.getConditions().stream()
                .map(MetricConditionDto::from)
                .collect(Collectors.toList());
    }

    private static void applyFromScalarDefaults(AgentFlowDtoBuilder builder,
                                                 AgentFlowProperties.FlowConfig cfg) {
        applyFromEnumDefaults(builder, cfg);
        applyFromNumericDefaults(builder, cfg);
        applyFromStringDefaults(builder, cfg);
    }

    private static void applyFromEnumDefaults(AgentFlowDtoBuilder builder,
                                               AgentFlowProperties.FlowConfig cfg) {
        builder.flowType(cfg.getFlowType() != null ? cfg.getFlowType().name() : "LLM");
        builder.source(cfg.getSource() != null ? cfg.getSource().name() : "LOKI");
        builder.tempoSpanMode(cfg.getTempoSpanMode() != null ? cfg.getTempoSpanMode().name() : "ALL_SPANS");
        builder.conditionLogic(cfg.getConditionLogic() != null ? cfg.getConditionLogic().name() : "AND");
        builder.judgmentMode(cfg.getJudgmentMode() != null ? cfg.getJudgmentMode() : "LLM");
    }

    private static void applyFromNumericDefaults(AgentFlowDtoBuilder builder,
                                                  AgentFlowProperties.FlowConfig cfg) {
        builder.tempoRandomSpanCount(cfg.getTempoRandomSpanCount() > 0 ? cfg.getTempoRandomSpanCount() : 10);
        builder.judgmentLimit(cfg.getJudgmentLimit() > 0 ? cfg.getJudgmentLimit() : 5);
        builder.sqlLookbackDays(cfg.getSqlLookbackDays() > 0 ? cfg.getSqlLookbackDays() : 7);
    }

    private static void applyFromStringDefaults(AgentFlowDtoBuilder builder,
                                                 AgentFlowProperties.FlowConfig cfg) {
        String prometheusTarget = cfg.getPrometheusTarget();
        String lokiMessage = cfg.getLokiMessage();
        String group = cfg.getGroup();

        builder.prometheusTarget(prometheusTarget != null && !prometheusTarget.isBlank()
                ? prometheusTarget.toLowerCase().trim() : "app");
        builder.lokiSeverity(cfg.getLokiSeverity() != null ? cfg.getLokiSeverity() : "warn");
        builder.lokiMessage(lokiMessage != null && !lokiMessage.isBlank() ? lokiMessage.trim() : null);
        builder.sqlQuery(cfg.getSqlQuery() != null ? cfg.getSqlQuery() : "");
        builder.group(group != null && !group.isBlank() ? group.trim() : null);
    }

    /** Convert to domain config object. */
    public AgentFlowProperties.FlowConfig toFlowConfig() {
        AgentFlowProperties.FlowConfig cfg = new AgentFlowProperties.FlowConfig();

        applyBasicFields(cfg);
        applyEnumFields(cfg);
        applyLokiAndModelFields(cfg);
        applyJudgingFields(cfg);

        if (logExclusions != null) {
            cfg.setLogExclusions(logExclusions.stream()
                    .map(LogExclusionDto::toLogExclusion)
                    .collect(Collectors.toList()));
        }

        if (regexPatterns != null) {
            cfg.setRegexPatterns(regexPatterns.stream()
                    .map(RegexPatternDto::toRegexPattern)
                    .collect(Collectors.toList()));
        }

        if (conditions != null) {
            cfg.setConditions(conditions.stream()
                    .map(MetricConditionDto::toMetricCondition)
                    .collect(Collectors.toList()));
        }

        return cfg;
    }

    private void applyBasicFields(AgentFlowProperties.FlowConfig cfg) {
        cfg.setName(name != null ? name : "unnamed-flow");
        cfg.setDescription(description != null ? description : "");
        cfg.setColor(color != null && !color.isBlank() ? color.trim() : null);
        cfg.setEnabled(enabled);
        cfg.setTest(test);
        cfg.setLogQuery(logQuery != null ? logQuery : "{service_name=~\".+\"}");
        cfg.setPromqlQuery(promqlQuery != null ? promqlQuery : "");
        cfg.setPrometheusTarget(resolvePrometheusTarget());
        applyTempoQueryFields(cfg);
        cfg.setOpensearchQuery(opensearchQuery != null ? opensearchQuery : "");
        cfg.setOpensearchIndex(opensearchIndex != null ? opensearchIndex : "");
        cfg.setTempoRandomSpanCount(tempoRandomSpanCount > 0 ? tempoRandomSpanCount : 10);
        cfg.setWindowMinutes(windowMinutes > 0 ? windowMinutes : 5);
        cfg.setIntervalSeconds(intervalSeconds > 0 ? intervalSeconds : 300);
        cfg.setMaxLines(maxLines > 0 ? maxLines : 200);
        cfg.setPrompt(prompt != null ? prompt : "");
        cfg.setJsScript(jsScript != null ? jsScript : "");
        cfg.setSqlQuery(sqlQuery != null ? sqlQuery : "");
        cfg.setSqlLookbackDays(sqlLookbackDays > 0 ? sqlLookbackDays : 7);
        cfg.setGroup(resolveGroup());
    }

    /** Returns the normalised prometheusTarget, defaulting to "app". */
    private String resolvePrometheusTarget() {
        return (prometheusTarget != null && !prometheusTarget.isBlank())
                ? prometheusTarget.toLowerCase().trim()
                : "app";
    }

    /** Returns the trimmed group name, or null if blank/absent. */
    private String resolveGroup() {
        return (group != null && !group.isBlank()) ? group.trim() : null;
    }

    private void applyTempoQueryFields(AgentFlowProperties.FlowConfig cfg) {
        cfg.setTempoQuery(tempoQuery != null ? tempoQuery : "");
        cfg.setTempoJsonFilter(tempoJsonFilter != null ? tempoJsonFilter : "");
    }

    private void applyEnumFields(AgentFlowProperties.FlowConfig cfg) {
        String tsm = tempoSpanMode != null ? tempoSpanMode.toUpperCase() : "ALL_SPANS";
        try {
            cfg.setTempoSpanMode(AgentFlowProperties.TempoSpanMode.valueOf(tsm));
        } catch (IllegalArgumentException e) {
            cfg.setTempoSpanMode(AgentFlowProperties.TempoSpanMode.ALL_SPANS);
        }

        String src = source != null ? source.toUpperCase() : "LOKI";
        try {
            cfg.setSource(AgentFlowProperties.DataSource.valueOf(src));
        } catch (IllegalArgumentException e) {
            cfg.setSource(AgentFlowProperties.DataSource.LOKI);
        }

        String ft = flowType != null ? flowType.toUpperCase() : "LLM";
        try {
            cfg.setFlowType(AgentFlowProperties.FlowType.valueOf(ft));
        } catch (IllegalArgumentException e) {
            cfg.setFlowType(AgentFlowProperties.FlowType.LLM);
        }

        String cl = conditionLogic != null ? conditionLogic.toUpperCase() : "AND";
        try {
            cfg.setConditionLogic(AgentFlowProperties.ConditionLogic.valueOf(cl));
        } catch (IllegalArgumentException e) {
            cfg.setConditionLogic(AgentFlowProperties.ConditionLogic.AND);
        }

        cfg.setConditionAlertCooldownMinutes(conditionAlertCooldownMinutes >= 0
                ? conditionAlertCooldownMinutes : 15);
    }

    private void applyLokiAndModelFields(AgentFlowProperties.FlowConfig cfg) {
        // Normalise: treat blank string as null (no override)
        cfg.setLlmModel(llmModel != null && !llmModel.isBlank() ? llmModel.trim() : null);
        cfg.setLokiSeverity(lokiSeverity != null && !lokiSeverity.isBlank() ? lokiSeverity.toLowerCase().trim() : "warn");
        cfg.setLokiMessage(lokiMessage != null && !lokiMessage.isBlank() ? lokiMessage.trim() : null);
        cfg.setLokiEntryPerSpan(lokiEntryPerSpan);
    }

    private void applyJudgingFields(AgentFlowProperties.FlowConfig cfg) {
        cfg.setVerifierModel(verifierModel != null && !verifierModel.isBlank() ? verifierModel.trim() : null);
        cfg.setJudgmentModel(judgmentModel != null && !judgmentModel.isBlank() ? judgmentModel.trim() : null);
        cfg.setJudgmentLimit(judgmentLimit > 0 ? judgmentLimit : 5);
        cfg.setVerifierPrompt(verifierPrompt != null && !verifierPrompt.isBlank() ? verifierPrompt : null);
        cfg.setJudgmentPrompt(judgmentPrompt != null && !judgmentPrompt.isBlank() ? judgmentPrompt : null);
        cfg.setJudgmentMode(judgmentMode != null && !judgmentMode.isBlank() ? judgmentMode.toUpperCase().trim() : "LLM");
        cfg.setJudgmentScript(judgmentScript != null && !judgmentScript.isBlank() ? judgmentScript : null);
    }
}
