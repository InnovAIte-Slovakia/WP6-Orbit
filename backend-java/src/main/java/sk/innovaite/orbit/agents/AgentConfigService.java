package sk.innovaite.orbit.agents;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;
import sk.innovaite.orbit.config.AgentFlowProperties;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;


/**
 * Manages the runtime agent flow configuration.
 *
 * It is working good.
 * <p>Responsibilities:
 * <ul>
 *   <li>Load the current YAML config from the external file (or in-memory fallback).</li>
 *   <li>Accept a new YAML string, validate it, persist it to the external file, and
 *       trigger a reload of {@link AgentFlowService}.</li>
 *   <li>Provide the current YAML content for the UI editor and download.</li>
 * </ul>
 *
 * <p>The external config file is searched in this order:
 * <ol>
 *   <li>{@code /config/agents.yml} (Docker mount path)</li>
 *   <li>{@code ./config/agents.yml} (local dev, relative to working directory)</li>
 * </ol>
 */
@Slf4j
@Service
public class AgentConfigService {

    // ── Configuration Paths ───────────────────────────────────────────────────
    /** Candidate paths for the external agents.yml file (in priority order). */
    private static final List<String> CONFIG_PATHS = List.of(
            "/config/agents.yml",
            "./config/agents.yml"
    );

    // ── Default Values ─────────────────────────────────────────────────────────
    private static final String DEFAULT_SPAN_MODE = "ALL_SPANS";
    private static final String DEFAULT_NAME_UNNAMED = "unnamed";
    private static final String DEFAULT_NAME_CONDITION = "unnamed-condition";
    private static final String DEFAULT_NAME_PATTERN = "unnamed-pattern";
    private static final String YAML_BLOCK_INDENT = "        ";
    private static final String KEY_DESCRIPTION = "description";

    /**
     * 32-color agent palette — alternating vivid/pastel, evenly spaced around the hue wheel.
     * The first 18 entries match the frontend FLOW_COLORS palette exactly.
     * The remaining 14 are extensions to cover future flows and reactivated ones.
     * When all colors are used the assignment cycles from the beginning.
     */
    static final String[] AGENT_PALETTE = {
        // ── Original 18 (matches frontend FLOW_COLORS) ──────────────────────
        "#dd2c2c", "#dfc6b9", "#dda22c", "#dfdfb9", "#a2dd2c", "#c6dfb9",
        "#2cdd2c", "#b9dfc6", "#2cdda2", "#b9dfdf", "#2ca2dd", "#b9c6df",
        "#2c2cdd", "#c6b9df", "#a22cdd", "#dfb9df", "#dd2ca2", "#dfb9c6",
        // ── Extension 14 ────────────────────────────────────────────────────
        "#e0e02c", "#f2f296", "#68e02c", "#b4f296", "#2ce068", "#96f2b4",
        "#2ce0e0", "#96f2f2", "#2c68e0", "#96b4f2", "#682ce0", "#b496f2",
        "#e02ce0", "#f296f2",
    };

    /**
     * Assign the first free palette color to every flow that has no color set.
     * Called before persisting when a flow is created or the config is imported.
     *
     * @param flows the full list of flows that will be persisted
     */
    static void assignMissingColors(List<AgentFlowProperties.FlowConfig> flows) {
        Set<String> used = flows.stream()
                .map(AgentFlowProperties.FlowConfig::getColor)
                .filter(c -> c != null && !c.isBlank())
                .collect(Collectors.toSet());
        for (AgentFlowProperties.FlowConfig flow : flows) {
            if (flow.getColor() == null || flow.getColor().isBlank()) {
                flow.setColor(nextFreeColor(used));
                used.add(flow.getColor());
            }
        }
    }

    /** Return the first palette color not present in {@code usedColors}, cycling if exhausted. */
    private static String nextFreeColor(Set<String> usedColors) {
        for (String c : AGENT_PALETTE) {
            if (!usedColors.contains(c)) return c;
        }
        // Palette exhausted — cycle from the start (should not happen with 32 colors and ~20 flows)
        return AGENT_PALETTE[0];
    }

    private final AgentFlowService agentFlowService;
    private final AgentFlowProperties agentFlowProperties;

    /** Kubernetes ConfigMap store — only created in CONFIGMAP persistence mode, null otherwise. */
    private final AgentConfigMapStore configMapStore;

    /** In-memory copy of the current YAML content. */
    private final AtomicReference<String> currentYaml = new AtomicReference<>("");

    /** Default YAML content used when no config file is found. */
    private static final String DEFAULT_YAML = """
            # ORBIT Agent Flows Configuration
            # Edit this YAML and click Apply to update flows at runtime.
            # Download to save to git.

            agents:
              enabled: true
              flows:
                - name: "loki-app-logs"
                  description: "Analyze application logs from Loki for anomalies"
                  enabled: true
                  flow-type: LLM
                  source: LOKI
                  log-query: '{service_name=~".+"}'
                  window-minutes: 5
                  interval-seconds: 300
                  max-lines: 200
                  prompt: |
                    You are an expert SRE analyzing application logs.
                    Analyze the following log entries from {from} to {to} and identify anomalies.

                    Respond ONLY in JSON (no markdown):
                    {"status":"ok"|"anomalies_found","summary":"...","findings":[{"severity":"critical|high|medium|low","description":"...","evidence":"..."}]}

                    LOG ENTRIES:
                    {logs}
            """;

    /** Path of the file that was successfully loaded (null if none found). */
    private final AtomicReference<Path> loadedPath = new AtomicReference<>();

    public AgentConfigService(AgentFlowService agentFlowService, AgentFlowProperties agentFlowProperties) {
        this.agentFlowService = agentFlowService;
        this.agentFlowProperties = agentFlowProperties;
        this.configMapStore = agentFlowProperties.getPersistenceMode() == AgentFlowProperties.PersistenceMode.CONFIGMAP
                ? new AgentConfigMapStore(agentFlowProperties)
                : null;
        // Load initial content — mode-aware (CONFIGMAP/RUNTIME_PERSISTENCE check their store first)
        this.currentYaml.set(loadFromFile());
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Return the current YAML configuration as a string.
     * This is what the UI editor displays.
     */
    public String getCurrentYaml() {
        return currentYaml.get();
    }

    /**
     * Apply a new YAML configuration string.
     *
     * <p>Steps:
     * <ol>
     *   <li>Parse and validate the YAML.</li>
     *   <li>Persist to the external file (if a writable path is available).</li>
     *   <li>Update the in-memory copy.</li>
     *   <li>Reload the agent flows.</li>
     * </ol>
     *
     * @param yaml the new YAML content
     * @throws IllegalArgumentException if the YAML is invalid
     */
    public void applyYaml(String yaml) throws IOException {
        // 1. Parse and validate
        AgentFlowProperties parsed = parseYaml(yaml);

        // 2. Persist to file — throws IOException on failure so the caller gets an exact error
        persistToFile(yaml);

        // 3. Update in-memory copy
        currentYaml.set(yaml);

        // 4. Reload flows
        agentFlowService.reload(parsed);

        log.info("Agent config applied: {} flows", parsed.getFlows().size());
    }

    /**
     * Parse and validate a YAML string and return the list of flows it contains,
     * WITHOUT persisting or reloading anything.
     * Used by the import preview endpoint so the UI can show what would be applied.
     *
     * @param yaml the YAML content to preview
     * @return list of {@link AgentFlowDto} objects parsed from the YAML
     * @throws IllegalArgumentException if the YAML is invalid
     */
    public List<AgentFlowDto> previewYaml(String yaml) {
        AgentFlowProperties parsed = parseYaml(yaml);
        return parsed.getFlows().stream()
                .map(AgentFlowDto::from)
                .collect(Collectors.toList());
    }

    /**
     * Return the path of the config source that was loaded (for display purposes).
     * In CONFIGMAP mode this is the runtime ConfigMap reference instead of a file path.
     */
    public String getConfigFilePath() {
        if (agentFlowProperties.getPersistenceMode() == AgentFlowProperties.PersistenceMode.CONFIGMAP
                && configMapStore != null) {
            return configMapStore.getConfigMapRef();
        }
        Path path = loadedPath.get();
        return path != null ? path.toAbsolutePath().toString() : "(none – using defaults)";
    }

    // ── Import mode ───────────────────────────────────────────────────────────

    /**
     * How to handle conflicts when importing flows that already exist.
     */
    public enum ImportMode {
        /** Overwrite any existing flow with the same name. */
        REWRITE,
        /** Keep existing flows; rename imported duplicates by appending -1, -2, … */
        DUPLICATE,
        /** Remove all existing flows before importing. */
        CLEAR_FIRST
    }

    /**
     * Apply a new YAML configuration string with a specific import mode.
     *
     * <ul>
     *   <li>{@link ImportMode#REWRITE}    – imported flows replace existing ones with the same name.</li>
     *   <li>{@link ImportMode#DUPLICATE}  – existing flows are kept; imported flows that clash get a
     *                                       unique suffix (-1, -2, …).</li>
     *   <li>{@link ImportMode#CLEAR_FIRST}– all existing flows are removed before importing.</li>
     * </ul>
     *
     * @param yaml       the YAML content to import
     * @param importMode how to handle conflicts
     * @return number of flows after the operation
     */
    public int applyYamlWithMode(String yaml, ImportMode importMode) throws IOException {
        AgentFlowProperties incoming = parseYaml(yaml);
        AgentFlowProperties current  = parseYaml(currentYaml.get());

        List<AgentFlowProperties.FlowConfig> existingFlows = current.getFlows();
        List<AgentFlowProperties.FlowConfig> incomingFlows = incoming.getFlows();

        List<AgentFlowProperties.FlowConfig> merged;

        switch (importMode) {
            case CLEAR_FIRST -> {
                // Discard all existing flows, use only incoming
                merged = new ArrayList<>(incomingFlows);
            }
            case REWRITE -> {
                // Start with existing flows; replace any that share a name with an incoming flow
                Map<String, AgentFlowProperties.FlowConfig> byName = new LinkedHashMap<>();
                for (AgentFlowProperties.FlowConfig f : existingFlows) byName.put(f.getName(), f);
                for (AgentFlowProperties.FlowConfig f : incomingFlows) byName.put(f.getName(), f);
                merged = new ArrayList<>(byName.values());
            }
            case DUPLICATE -> {
                merged = mergeWithDuplicateSuffix(existingFlows, incomingFlows);
            }
            default -> merged = new ArrayList<>(incomingFlows);
        }

        current.setFlows(merged);
        String newYaml = serializeToYaml(current);
        applyYaml(newYaml);
        return merged.size();
    }

    /**
     * Return the YAML representation of a single flow identified by {@code name}.
     * The returned YAML has the same outer structure as the full agents.yml but
     * contains only the one requested flow (no flow-groups section).
     * A header comment is prepended so the UI can orient the user.
     *
     * @param name flow name
     * @return YAML text for the single flow, or empty if not found
     */
    public Optional<String> getFlowYaml(String name) {
        AgentFlowProperties props = parseYaml(currentYaml.get());
        Optional<AgentFlowProperties.FlowConfig> found = props.getFlows().stream()
                .filter(f -> f.getName().equals(name))
                .findFirst();
        if (found.isEmpty()) return Optional.empty();

        // Build a minimal wrapper that contains only this one flow
        AgentFlowProperties single = new AgentFlowProperties();
        single.setEnabled(props.isEnabled());
        single.setFlowGroups(Collections.emptyList());
        single.setFlows(List.of(found.get()));

        String body = serializeToYaml(single);
        // Prepend a scoped comment so the user knows what they are editing
        String header = "# YAML for flow: \"" + name + "\"\n"
                      + "# Edit and Save — only this flow will be updated.\n"
                      + "# The 'name' field is read-only and cannot be changed here.\n\n";
        return Optional.of(header + body);
    }

    /**
     * Parse a single-flow YAML (as returned by {@link #getFlowYaml}), validate that
     * the flow name matches {@code originalName} (name changes are not allowed here),
     * and delegate to {@link #updateFlow} to persist.
     *
     * @param originalName the name used to locate the existing flow
     * @param yaml         the scoped YAML submitted from the editor
     * @throws IllegalArgumentException if the YAML is invalid, contains no flows,
     *                                  or the name inside the YAML differs from {@code originalName}
     * @throws IOException              if persistence fails
     */
    public AgentFlowDto updateFlowFromYaml(String originalName, String yaml) throws IOException {
        AgentFlowProperties parsed = parseYaml(yaml);
        if (parsed.getFlows() == null || parsed.getFlows().isEmpty()) {
            throw new IllegalArgumentException(
                    "The submitted YAML contains no flows. Make sure the YAML has an 'agents.flows' list.");
        }
        AgentFlowProperties.FlowConfig fc = parsed.getFlows().get(0);
        if (!originalName.equals(fc.getName())) {
            throw new IllegalArgumentException(
                    "Flow name cannot be changed via the YAML editor. "
                    + "Expected name: \"" + originalName + "\", found: \"" + fc.getName() + "\".");
        }
        return updateFlow(originalName, AgentFlowDto.from(fc));
    }

    /**
     * Export a subset of flows (by name) as a YAML string.
     * Flows not found are silently skipped.
     *
     * @param names set of flow names to export; if null/empty, all flows are exported
     * @return YAML string containing only the requested flows
     */
    public String exportSelectedFlows(Set<String> names) {
        AgentFlowProperties props = parseYaml(currentYaml.get());
        if (names == null || names.isEmpty()) {
            return currentYaml.get();
        }
        List<AgentFlowProperties.FlowConfig> selected = props.getFlows().stream()
                .filter(f -> names.contains(f.getName()))
                .collect(Collectors.toList());
        props.setFlows(selected);
        return serializeToYaml(props);
    }

    // ── Flow CRUD API ─────────────────────────────────────────────────────────

    /**
     * Return all configured flows as DTOs.
     */
    public List<AgentFlowDto> getAllFlows() {
        AgentFlowProperties props = parseYaml(currentYaml.get());
        return props.getFlows().stream()
                .map(AgentFlowDto::from)
                .collect(Collectors.toList());
    }

    /**
     * Return a single flow by name, or empty if not found.
     */
    public Optional<AgentFlowDto> getFlow(String name) {
        return getAllFlows().stream()
                .filter(f -> f.getName().equals(name))
                .findFirst();
    }

    /**
     * Create a new flow. Throws {@link IllegalArgumentException} if a flow with the same name already exists.
     */
    public AgentFlowDto createFlow(AgentFlowDto dto) throws IOException {
        AgentFlowProperties props = parseYaml(currentYaml.get());
        boolean exists = props.getFlows().stream().anyMatch(f -> f.getName().equals(dto.getName()));
        if (exists) {
            throw new IllegalArgumentException("A flow with name '" + dto.getName() + "' already exists");
        }
        props.getFlows().add(dto.toFlowConfig());
        // Ensure every flow has a unique palette color (auto-assigns free color to new flow if none set)
        assignMissingColors(props.getFlows());
        String newYaml = serializeToYaml(props);
        applyYaml(newYaml);
        // Return the DTO with the assigned color so the frontend can show it immediately
        AgentFlowProperties.FlowConfig saved = props.getFlows().stream()
                .filter(f -> f.getName().equals(dto.getName()))
                .findFirst().orElse(null);
        return saved != null ? AgentFlowDto.from(saved) : dto;
    }

    /**
     * Update an existing flow identified by {@code name}.
     * Throws {@link IllegalArgumentException} if not found.
     */
    public AgentFlowDto updateFlow(String name, AgentFlowDto dto) throws IOException {
        AgentFlowProperties props = parseYaml(currentYaml.get());
        List<AgentFlowProperties.FlowConfig> flows = props.getFlows();
        int idx = -1;
        for (int i = 0; i < flows.size(); i++) {
            if (flows.get(i).getName().equals(name)) { idx = i; break; }
        }
        if (idx < 0) {
            throw new IllegalArgumentException("Flow '" + name + "' not found");
        }
        // If name changed, check for conflicts
        if (!name.equals(dto.getName())) {
            boolean conflict = flows.stream().anyMatch(f -> f.getName().equals(dto.getName()));
            if (conflict) {
                throw new IllegalArgumentException("A flow with name '" + dto.getName() + "' already exists");
            }
        }
        flows.set(idx, dto.toFlowConfig());
        String newYaml = serializeToYaml(props);
        applyYaml(newYaml);
        return dto;
    }

    /**
     * Delete a flow by name. Throws {@link IllegalArgumentException} if not found.
     */
    public void deleteFlow(String name) throws IOException {
        AgentFlowProperties props = parseYaml(currentYaml.get());
        boolean removed = props.getFlows().removeIf(f -> f.getName().equals(name));
        if (!removed) {
            throw new IllegalArgumentException("Flow '" + name + "' not found");
        }
        String newYaml = serializeToYaml(props);
        applyYaml(newYaml);
    }

    // ── Group CRUD API ────────────────────────────────────────────────────────

    /**
     * Return all configured flow groups as DTOs.
     */
    public List<AgentFlowDto.FlowGroupDto> getAllGroups() {
        AgentFlowProperties props = parseYaml(currentYaml.get());
        List<AgentFlowProperties.FlowGroup> groups = props.getFlowGroups();
        if (groups == null) return new ArrayList<>();
        return groups.stream()
                .map(AgentFlowDto.FlowGroupDto::from)
                .collect(Collectors.toList());
    }

    /**
     * Create a new flow group. Throws {@link IllegalArgumentException} if a group with the same name already exists
     * or if the name is blank.
     */
    public AgentFlowDto.FlowGroupDto createGroup(AgentFlowDto.FlowGroupDto dto) throws IOException {
        if (dto.getName() == null || dto.getName().isBlank()) {
            throw new IllegalArgumentException("Group name must not be blank");
        }
        AgentFlowProperties props = parseYaml(currentYaml.get());
        List<AgentFlowProperties.FlowGroup> groups = props.getFlowGroups();
        if (groups == null) { groups = new ArrayList<>(); props.setFlowGroups(groups); }
        String trimmedName = dto.getName().trim();
        boolean exists = groups.stream().anyMatch(g -> g.getName().equals(trimmedName));
        if (exists) {
            throw new IllegalArgumentException("A group with name '" + trimmedName + "' already exists");
        }
        groups.add(dto.toFlowGroup());
        String newYaml = serializeToYaml(props);
        applyYaml(newYaml);
        return dto;
    }

    /**
     * Update an existing group. If the name changes, also updates all flows that referenced the old name.
     * Throws {@link IllegalArgumentException} if not found or new name conflicts.
     */
    public AgentFlowDto.FlowGroupDto updateGroup(String name, AgentFlowDto.FlowGroupDto dto) throws IOException {
        AgentFlowProperties props = parseYaml(currentYaml.get());
        List<AgentFlowProperties.FlowGroup> groups = props.getFlowGroups();
        if (groups == null) groups = new ArrayList<>();
        int idx = -1;
        for (int i = 0; i < groups.size(); i++) {
            if (groups.get(i).getName().equals(name)) { idx = i; break; }
        }
        if (idx < 0) {
            throw new IllegalArgumentException("Group '" + name + "' not found");
        }
        String newName = dto.getName() != null ? dto.getName().trim() : name;
        // Check for name conflict (if renaming)
        if (!name.equals(newName)) {
            boolean conflict = groups.stream().anyMatch(g -> g.getName().equals(newName));
            if (conflict) {
                throw new IllegalArgumentException("A group with name '" + newName + "' already exists");
            }
            // Rename group reference in all flows
            for (AgentFlowProperties.FlowConfig flow : props.getFlows()) {
                if (name.equals(flow.getGroup())) {
                    flow.setGroup(newName);
                }
            }
        }
        groups.set(idx, dto.toFlowGroup());
        String newYaml = serializeToYaml(props);
        applyYaml(newYaml);
        return dto;
    }

    /**
     * Delete a group by name. Flows that belonged to this group become ungrouped.
     * Throws {@link IllegalArgumentException} if not found.
     */
    public void deleteGroup(String name) throws IOException {
        AgentFlowProperties props = parseYaml(currentYaml.get());
        List<AgentFlowProperties.FlowGroup> groups = props.getFlowGroups();
        if (groups == null) groups = new ArrayList<>();
        boolean removed = groups.removeIf(g -> g.getName().equals(name));
        if (!removed) {
            throw new IllegalArgumentException("Group '" + name + "' not found");
        }
        // Ungroup all flows that referenced the deleted group
        for (AgentFlowProperties.FlowConfig flow : props.getFlows()) {
            if (name.equals(flow.getGroup())) {
                flow.setGroup(null);
            }
        }
        String newYaml = serializeToYaml(props);
        applyYaml(newYaml);
    }

    /**
     * Serialize {@link AgentFlowProperties} back to a clean YAML string.
     * Uses manual string building to guarantee correct indentation and
     * literal-block-scalar style for the prompt field (which may contain
     * YAML-special characters like { and }).
     */
    private String serializeToYaml(AgentFlowProperties props) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ORBIT Agent Flows Configuration\n");
        sb.append("# Generated by the UI management screen.\n");
        sb.append("# You can edit this YAML directly and click Apply, or Download for git.\n");
        sb.append("\n");
        sb.append("agents:\n");
        sb.append("  enabled: ").append(props.isEnabled()).append("\n");

        serializeFlowGroups(sb, props);

        sb.append("\n");
        sb.append("  flows:\n");

        for (AgentFlowProperties.FlowConfig flow : props.getFlows()) {
            AgentFlowProperties.FlowType flowType = flow.getFlowType() != null ? flow.getFlowType() : AgentFlowProperties.FlowType.LLM;
            AgentFlowProperties.DataSource source = flow.getSource() != null ? flow.getSource() : AgentFlowProperties.DataSource.LOKI;

            sb.append("\n");
            serializeFlowHeader(sb, flow, flowType, source);
            serializeSourceQuery(sb, flow, source);
            serializeCommonFlowFields(sb, flow);
            serializeFlowType(sb, flow, flowType);
        }

        return sb.toString();
    }

    private void serializeFlowGroups(StringBuilder sb, AgentFlowProperties props) {
        if (props.getFlowGroups() == null || props.getFlowGroups().isEmpty()) {
            return;
        }
        sb.append("\n");
        sb.append("  flow-groups:\n");
        for (AgentFlowProperties.FlowGroup g : props.getFlowGroups()) {
            sb.append("    - name: ").append(yamlQuote(g.getName())).append("\n");
            if (g.getDescription() != null && !g.getDescription().isBlank()) {
                sb.append("      description: ").append(yamlQuote(g.getDescription())).append("\n");
            }
            if (g.getColor() != null && !g.getColor().isBlank()) {
                sb.append("      color: ").append(yamlQuote(g.getColor())).append("\n");
            }
        }
    }

    private void serializeFlowType(StringBuilder sb, AgentFlowProperties.FlowConfig flow,
                                    AgentFlowProperties.FlowType flowType) {
        if (flowType == AgentFlowProperties.FlowType.REGEX) {
            serializeRegexFlowType(sb, flow);
        } else if (flowType == AgentFlowProperties.FlowType.CONDITION) {
            serializeConditionFlowType(sb, flow);
        } else if (flowType == AgentFlowProperties.FlowType.JS) {
            serializeJsFlowType(sb, flow);
        } else if (flowType == AgentFlowProperties.FlowType.LLM_LOG_JS) {
            serializeLlmLogJsFlowType(sb, flow);
        } else {
            serializeLlmFlowType(sb, flow, flowType);
        }
    }

    /** Quote a YAML scalar value with double quotes, escaping internal double quotes. */
    private static String yamlQuote(String value) {
        if (value == null) return "\"\"";
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private void serializeFlowHeader(StringBuilder sb, AgentFlowProperties.FlowConfig flow,
                                     AgentFlowProperties.FlowType flowType,
                                     AgentFlowProperties.DataSource source) {
        sb.append("    - name: ").append(yamlQuote(flow.getName())).append("\n");
        sb.append("      description: ").append(yamlQuote(flow.getDescription())).append("\n");
        sb.append("      enabled: ").append(flow.isEnabled()).append("\n");
        if (flow.isTest()) {
            sb.append("      test: true\n");
        }
        if (flow.getGroup() != null && !flow.getGroup().isBlank()) {
            sb.append("      group: ").append(yamlQuote(flow.getGroup())).append("\n");
        }
        if (flow.getColor() != null && !flow.getColor().isBlank()) {
            sb.append("      color: ").append(yamlQuote(flow.getColor())).append("\n");
        }
        sb.append("      flow-type: ").append(flowType.name()).append("\n");
        sb.append("      source: ").append(source.name()).append("\n");
        if (source == AgentFlowProperties.DataSource.PROMETHEUS) {
            String target = flow.getPrometheusTarget() != null && !flow.getPrometheusTarget().isBlank()
                    ? flow.getPrometheusTarget().toLowerCase().trim() : "app";
            sb.append("      prometheus-target: ").append(target).append("\n");
        }
    }

    private void serializeSourceQuery(StringBuilder sb, AgentFlowProperties.FlowConfig flow,
                                      AgentFlowProperties.DataSource source) {
        if (source == AgentFlowProperties.DataSource.LLM_LOG) {
            sb.append("");
        } else if (source == AgentFlowProperties.DataSource.PROMETHEUS) {
            sb.append("      promql-query: ").append(yamlQuote(flow.getPromqlQuery() != null ? flow.getPromqlQuery() : "")).append("\n");
        } else if (source == AgentFlowProperties.DataSource.TEMPO) {
            serializeTempoSourceQuery(sb, flow);
        } else if (source == AgentFlowProperties.DataSource.OPENSEARCH) {
            sb.append("      opensearch-query: ").append(yamlQuote(flow.getOpensearchQuery() != null ? flow.getOpensearchQuery() : "")).append("\n");
            sb.append("      opensearch-index: ").append(yamlQuote(flow.getOpensearchIndex() != null ? flow.getOpensearchIndex() : "")).append("\n");
        } else {
            sb.append("      log-query: ").append(yamlQuote(flow.getLogQuery())).append("\n");
            serializeLogExclusions(sb, flow);
        }
    }

    private void serializeLogExclusions(StringBuilder sb, AgentFlowProperties.FlowConfig flow) {
        List<AgentFlowProperties.LogExclusion> exclusions = flow.getLogExclusions();
        if (exclusions == null || exclusions.isEmpty()) return;
        sb.append("      log-exclusions:\n");
        for (AgentFlowProperties.LogExclusion ex : exclusions) {
            String match = ex.getMatch() != null ? ex.getMatch().name().toLowerCase() : "contains";
            sb.append("        - match: ").append(match).append("\n");
            sb.append("          pattern: ").append(yamlQuote(ex.getPattern() != null ? ex.getPattern() : "")).append("\n");
            if (ex.getReason() != null && !ex.getReason().isBlank()) {
                sb.append("          reason: ").append(yamlQuote(ex.getReason())).append("\n");
            }
        }
    }

    private void serializeTempoSourceQuery(StringBuilder sb, AgentFlowProperties.FlowConfig flow) {
        sb.append("      tempo-query: ").append(yamlQuote(flow.getTempoQuery() != null ? flow.getTempoQuery() : "")).append("\n");
        String jsonFilter = flow.getTempoJsonFilter();
        if (jsonFilter != null && !jsonFilter.isBlank()) {
            sb.append("      tempo-json-filter: ").append(yamlQuote(jsonFilter)).append("\n");
        }
        AgentFlowProperties.TempoSpanMode spanMode = flow.getTempoSpanMode() != null
                ? flow.getTempoSpanMode() : AgentFlowProperties.TempoSpanMode.ALL_SPANS;
        sb.append("      tempo-span-mode: ").append(spanMode.name()).append("\n");
        if (spanMode == AgentFlowProperties.TempoSpanMode.RANDOM_SPANS) {
            sb.append("      tempo-random-span-count: ").append(
                    flow.getTempoRandomSpanCount() > 0 ? flow.getTempoRandomSpanCount() : 10).append("\n");
        }
    }

    private void serializeCommonFlowFields(StringBuilder sb, AgentFlowProperties.FlowConfig flow) {
        sb.append("      window-minutes: ").append(flow.getWindowMinutes()).append("\n");
        sb.append("      interval-seconds: ").append(flow.getIntervalSeconds()).append("\n");
        sb.append("      max-lines: ").append(flow.getMaxLines()).append("\n");
        sb.append("      loki-severity: ").append(flow.getLokiSeverity() != null ? flow.getLokiSeverity() : "warn").append("\n");
        if (flow.getLokiMessage() != null && !flow.getLokiMessage().isBlank()) {
            sb.append("      loki-message: ").append(yamlQuote(flow.getLokiMessage())).append("\n");
        }
    }

    private void serializeRegexFlowType(StringBuilder sb, AgentFlowProperties.FlowConfig flow) {
        sb.append("      regex-patterns:\n");
        if (flow.getRegexPatterns() != null && !flow.getRegexPatterns().isEmpty()) {
            for (AgentFlowProperties.RegexPattern rp : flow.getRegexPatterns()) {
                sb.append("        - name: ").append(yamlQuote(rp.getName())).append("\n");
                sb.append("          pattern: ").append(yamlQuote(rp.getPattern())).append("\n");
                sb.append("          severity: ").append(rp.getSeverity() != null ? rp.getSeverity() : "high").append("\n");
                sb.append("          description: ").append(yamlQuote(rp.getDescription())).append("\n");
            }
        }
    }

    private void serializeConditionFlowType(StringBuilder sb, AgentFlowProperties.FlowConfig flow) {
        AgentFlowProperties.ConditionLogic logic = flow.getConditionLogic() != null
                ? flow.getConditionLogic() : AgentFlowProperties.ConditionLogic.AND;
        sb.append("      condition-logic: ").append(logic.name()).append("\n");
        sb.append("      condition-alert-cooldown-minutes: ").append(flow.getConditionAlertCooldownMinutes()).append("\n");
        sb.append("      conditions:\n");
        if (flow.getConditions() != null && !flow.getConditions().isEmpty()) {
            for (AgentFlowProperties.MetricCondition mc : flow.getConditions()) {
                sb.append("        - name: ").append(yamlQuote(mc.getName())).append("\n");
                sb.append("          metric: ").append(yamlQuote(mc.getMetric())).append("\n");
                sb.append("          operator: ").append(yamlQuote(mc.getOperator())).append("\n");
                sb.append("          threshold: ").append(mc.getThreshold()).append("\n");
                sb.append("          severity: ").append(mc.getSeverity() != null ? mc.getSeverity() : "high").append("\n");
                sb.append("          description: ").append(yamlQuote(mc.getDescription())).append("\n");
                if (mc.getLabelFilter() != null && !mc.getLabelFilter().isEmpty()) {
                    sb.append("          label-filter:\n");
                    mc.getLabelFilter().forEach((k, v) ->
                        sb.append("            ").append(k).append(": ").append(yamlQuote(v)).append("\n"));
                }
            }
        }
    }

    private void serializeJsFlowType(StringBuilder sb, AgentFlowProperties.FlowConfig flow) {
        sb.append("      js-script: |\n");
        String jsScript = flow.getJsScript() != null ? flow.getJsScript() : "";
        for (String line : jsScript.split("\n", -1)) {
            sb.append(YAML_BLOCK_INDENT).append(line).append("\n");
        }
    }

    private void serializeLlmLogJsFlowType(StringBuilder sb, AgentFlowProperties.FlowConfig flow) {
        if (flow.getJudgmentLimit() > 0) {
            sb.append("      judgment-limit: ").append(flow.getJudgmentLimit()).append("\n");
        }
        String sqlQuery = flow.getSqlQuery();
        if (sqlQuery != null && !sqlQuery.isBlank()) {
            sb.append("      sql-query: ").append(yamlQuote(sqlQuery)).append("\n");
        }
        if (flow.getSqlLookbackDays() > 0 && flow.getSqlLookbackDays() != 7) {
            sb.append("      sql-lookback-days: ").append(flow.getSqlLookbackDays()).append("\n");
        }
        sb.append("      js-script: |\n");
        String jsScript = flow.getJsScript() != null ? flow.getJsScript() : "";
        for (String line : jsScript.split("\n", -1)) {
            sb.append(YAML_BLOCK_INDENT).append(line).append("\n");
        }
    }

    private void serializeLlmFlowType(StringBuilder sb, AgentFlowProperties.FlowConfig flow,
                                       AgentFlowProperties.FlowType flowType) {
        if (flow.getLlmModel() != null && !flow.getLlmModel().isBlank()) {
            sb.append("      llm-model: ").append(yamlQuote(flow.getLlmModel())).append("\n");
        }
        if (flowType == AgentFlowProperties.FlowType.JUDGING) {
            serializeJudgingFields(sb, flow);
        }
        if (flow.isLokiEntryPerSpan()) {
            sb.append("      loki-entry-per-span: true\n");
        }
        String prompt = flow.getPrompt() != null ? flow.getPrompt() : "";
        appendYamlBlockScalar(sb, "prompt", prompt);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static boolean isPresent(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean isNonDefaultJudgmentMode(String mode) {
        return isPresent(mode) && !mode.equalsIgnoreCase("LLM");
    }

    private void appendYamlBlockScalar(StringBuilder sb, String key, String value) {
        sb.append("      ").append(key).append(": |\n");
        for (String line : value.split("\n", -1)) {
            sb.append(YAML_BLOCK_INDENT).append(line).append("\n");
        }
    }

    private void serializeJudgingFields(StringBuilder sb, AgentFlowProperties.FlowConfig flow) {
        if (flow.getJudgmentLimit() > 0) {
            sb.append("      judgment-limit: ").append(flow.getJudgmentLimit()).append("\n");
        }
        String judgingSqlQuery = flow.getSqlQuery();
        if (isPresent(judgingSqlQuery)) {
            sb.append("      sql-query: ").append(yamlQuote(judgingSqlQuery)).append("\n");
        }
        if (flow.getSqlLookbackDays() > 0 && flow.getSqlLookbackDays() != 7) {
            sb.append("      sql-lookback-days: ").append(flow.getSqlLookbackDays()).append("\n");
        }
        if (isPresent(flow.getVerifierModel())) {
            sb.append("      verifier-model: ").append(yamlQuote(flow.getVerifierModel())).append("\n");
        }
        if (isPresent(flow.getJudgmentModel())) {
            sb.append("      judgment-model: ").append(yamlQuote(flow.getJudgmentModel())).append("\n");
        }
        String judgmentMode = flow.getJudgmentMode();
        if (isNonDefaultJudgmentMode(judgmentMode)) {
            sb.append("      judgment-mode: ").append(yamlQuote(judgmentMode)).append("\n");
        }
        String judgmentScript = flow.getJudgmentScript();
        if (isPresent(judgmentScript)) {
            appendYamlBlockScalar(sb, "judgment-script", judgmentScript);
        }
        String verifierPrompt = flow.getVerifierPrompt();
        if (isPresent(verifierPrompt)) {
            appendYamlBlockScalar(sb, "verifier-prompt", verifierPrompt);
        }
        String judgmentPrompt = flow.getJudgmentPrompt();
        if (isPresent(judgmentPrompt)) {
            appendYamlBlockScalar(sb, "judgment-prompt", judgmentPrompt);
        }
    }

    private String loadFromFile() {
        AgentFlowProperties.PersistenceMode mode = agentFlowProperties.getPersistenceMode();
        log.info("Agent config persistence mode: {}", mode);

        if (mode == AgentFlowProperties.PersistenceMode.CONFIGMAP && configMapStore != null) {
            // In CONFIGMAP mode, the runtime ConfigMap is the authoritative UI-owned state.
            // On first boot (or when the Kubernetes API is unreachable) fall back to the
            // Git-sourced seed so the application still starts and serves flows.
            try {
                Optional<String> fromConfigMap = configMapStore.load();
                if (fromConfigMap.isPresent()) {
                    loadedPath.set(null);
                    log.info("Loaded agent config from runtime ConfigMap: {}", configMapStore.getConfigMapRef());
                    return fromConfigMap.get();
                }
                log.info("Runtime ConfigMap {} not found (first boot?) — falling back to Git source",
                        configMapStore.getConfigMapRef());
            } catch (IOException e) {
                log.warn("Failed to read runtime ConfigMap {}: {} — falling back to Git source",
                        configMapStore.getConfigMapRef(), e.getMessage());
            }
        }

        if (mode == AgentFlowProperties.PersistenceMode.RUNTIME_PERSISTENCE) {
            // In RUNTIME_PERSISTENCE mode, prefer the writable runtime file if it exists.
            // This ensures that UI edits survive restarts independently of the Git source.
            Path runtimePath = Paths.get(agentFlowProperties.getRuntimePersistencePath());
            if (Files.exists(runtimePath) && Files.isReadable(runtimePath)) {
                try {
                    String content = Files.readString(runtimePath, StandardCharsets.UTF_8);
                    loadedPath.set(runtimePath);
                    log.info("Loaded agent config from runtime-persistence path: {}", runtimePath.toAbsolutePath());
                    return content;
                } catch (IOException e) {
                    log.warn("Failed to read runtime-persistence file {}: {} — falling back to Git source",
                            runtimePath, e.getMessage());
                }
            } else {
                log.info("Runtime-persistence file not found at {} (first boot?) — falling back to Git source",
                        runtimePath.toAbsolutePath());
            }
        }

        // GIT mode, or RUNTIME_PERSISTENCE first-boot fallback: read from the Git-sourced file.
        for (String candidate : CONFIG_PATHS) {
            Path path = Paths.get(candidate);
            if (Files.exists(path) && Files.isReadable(path)) {
                try {
                    String content = Files.readString(path, StandardCharsets.UTF_8);
                    loadedPath.set(path);
                    log.info("Loaded agent config from Git source: {}", path.toAbsolutePath());
                    return content;
                } catch (IOException e) {
                    log.warn("Failed to read {}: {}", path, e.getMessage());
                }
            }
        }
        log.info("No external agents.yml found – editor will show default config");
        return DEFAULT_YAML;
    }

    private void persistToFile(String yaml) throws IOException {
        AgentFlowProperties.PersistenceMode mode = agentFlowProperties.getPersistenceMode();

        if (mode == AgentFlowProperties.PersistenceMode.CONFIGMAP && configMapStore != null) {
            // Write exclusively to the runtime ConfigMap via the Kubernetes API.
            // The Git-sourced file is never touched, keeping the Git source clean.
            try {
                configMapStore.save(yaml);
                loadedPath.set(null);
                log.info("Agent config persisted to runtime ConfigMap: {}", configMapStore.getConfigMapRef());
                return;
            } catch (IOException e) {
                throw new IOException(
                        "Failed to persist agent config to runtime ConfigMap "
                        + configMapStore.getConfigMapRef() + ": " + rootCause(e)
                        + " — your change was NOT saved and will be lost on restart.", e);
            }
        }

        if (mode == AgentFlowProperties.PersistenceMode.RUNTIME_PERSISTENCE) {
            // Write exclusively to the runtime-persistence path.
            // The Git-sourced file is never touched, keeping the Git source clean.
            Path runtimePath = Paths.get(agentFlowProperties.getRuntimePersistencePath());
            try {
                Path parent = runtimePath.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(runtimePath, yaml, StandardCharsets.UTF_8);
                loadedPath.set(runtimePath);
                log.info("Agent config persisted to runtime-persistence path: {}", runtimePath.toAbsolutePath());
                return;
            } catch (IOException e) {
                throw new IOException(
                        "Failed to persist agent config to runtime-persistence path "
                        + runtimePath.toAbsolutePath() + ": " + rootCause(e)
                        + " — your change was NOT saved and will be lost on restart.", e);
            }
        }

        // GIT mode: try to write to the loaded path first, then fall back to candidates.
        List<Path> candidates = new ArrayList<>();
        Path loaded = loadedPath.get();
        if (loaded != null) candidates.add(loaded);
        for (String c : CONFIG_PATHS) candidates.add(Paths.get(c));

        IOException lastError = null;
        for (Path path : candidates) {
            try {
                Path parent = path.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                Files.writeString(path, yaml, StandardCharsets.UTF_8);
                loadedPath.set(path);
                log.info("Agent config persisted to Git source: {}", path.toAbsolutePath());
                return;
            } catch (IOException e) {
                log.warn("Cannot write to {}: {}", path, e.getMessage());
                lastError = e;
            }
        }
        throw new IOException(
                "Could not persist agent config to any file (tried: "
                + candidates.stream().map(p -> p.toAbsolutePath().toString())
                              .collect(java.util.stream.Collectors.joining(", "))
                + ") — your change was NOT saved and will be lost on restart."
                + (lastError != null ? " Last error: " + rootCause(lastError) : ""),
                lastError);
    }

    @SuppressWarnings("unchecked")
    private AgentFlowProperties parseYaml(String yaml) {
        try {
            Yaml snakeYaml = new Yaml();
            Map<String, Object> root = snakeYaml.load(yaml);
            if (root == null) root = new LinkedHashMap<>();

            AgentFlowProperties props = new AgentFlowProperties();

            Map<String, Object> agentsMap = (Map<String, Object>) root.getOrDefault("agents", new LinkedHashMap<>());
            props.setEnabled(Boolean.parseBoolean(String.valueOf(agentsMap.getOrDefault("enabled", "true"))));

            // Parse flow groups
            List<Map<String, Object>> groupsList = (List<Map<String, Object>>) agentsMap.getOrDefault("flow-groups", new ArrayList<>());
            List<AgentFlowProperties.FlowGroup> groups = new ArrayList<>();
            for (Map<String, Object> groupMap : groupsList) {
                AgentFlowProperties.FlowGroup g = new AgentFlowProperties.FlowGroup();
                g.setName(str(groupMap, "name", ""));
                g.setDescription(str(groupMap, KEY_DESCRIPTION, ""));
                g.setColor(str(groupMap, "color", ""));
                if (!g.getName().isBlank()) {
                    groups.add(g);
                }
            }
            props.setFlowGroups(groups);

            List<Map<String, Object>> flowsList = (List<Map<String, Object>>) agentsMap.getOrDefault("flows", new ArrayList<>());
            List<AgentFlowProperties.FlowConfig> flows = new ArrayList<>();

            for (Map<String, Object> flowMap : flowsList) {
                flows.add(parseFlowConfig(flowMap));
            }

            props.setFlows(flows);
            return props;

        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid YAML: " + e.getMessage(), e);
        }
    }

    private AgentFlowProperties.FlowConfig parseFlowConfig(Map<String, Object> flowMap) {
        AgentFlowProperties.FlowConfig flow = new AgentFlowProperties.FlowConfig();
        flow.setName(str(flowMap, "name", DEFAULT_NAME_UNNAMED));
        flow.setDescription(str(flowMap, KEY_DESCRIPTION, ""));
        flow.setEnabled(Boolean.parseBoolean(str(flowMap, "enabled", "true")));
        flow.setTest(Boolean.parseBoolean(str(flowMap, "test", "false")));
        String groupVal = str(flowMap, "group", null);
        flow.setGroup(groupVal != null && !groupVal.isBlank() ? groupVal.trim() : null);
        String colorVal = str(flowMap, "color", null);
        flow.setColor(colorVal != null && !colorVal.isBlank() ? colorVal.trim() : null);
        flow.setLogQuery(str(flowMap, "log-query", "{service_name=~\".+\"}"));
        flow.setPromqlQuery(str(flowMap, "promql-query", ""));
        flow.setTempoQuery(str(flowMap, "tempo-query", ""));
        flow.setTempoJsonFilter(str(flowMap, "tempo-json-filter", ""));
        flow.setOpensearchQuery(str(flowMap, "opensearch-query", ""));
        flow.setOpensearchIndex(str(flowMap, "opensearch-index", ""));

        parseTempoSpanMode(flow, flowMap);

        flow.setTempoRandomSpanCount(intVal(flowMap, "tempo-random-span-count", 10));
        flow.setWindowMinutes(intVal(flowMap, "window-minutes", 5));
        flow.setIntervalSeconds(intVal(flowMap, "interval-seconds", 300));
        flow.setMaxLines(intVal(flowMap, "max-lines", 200));
        flow.setPrompt(str(flowMap, "prompt", flow.getPrompt()));
        flow.setJsScript(str(flowMap, "js-script", ""));
        flow.setSqlQuery(str(flowMap, "sql-query", ""));
        flow.setSqlLookbackDays(intVal(flowMap, "sql-lookback-days", 7));

        parseLlmModelFields(flow, flowMap);
        parseLokiFields(flow, flowMap);
        parseFlowTypeAndSource(flow, flowMap);

        flow.setConditions(parseConditions(flowMap));
        flow.setRegexPatterns(parseRegexPatterns(flowMap));
        flow.setLogExclusions(parseLogExclusions(flowMap));

        return flow;
    }

    private void parseTempoSpanMode(AgentFlowProperties.FlowConfig flow, Map<String, Object> flowMap) {
        String tempoSpanModeStr = str(flowMap, "tempo-span-mode", DEFAULT_SPAN_MODE).toUpperCase();
        try {
            flow.setTempoSpanMode(AgentFlowProperties.TempoSpanMode.valueOf(tempoSpanModeStr));
        } catch (IllegalArgumentException e) {
            flow.setTempoSpanMode(AgentFlowProperties.TempoSpanMode.ALL_SPANS);
        }
    }

    private void parseLlmModelFields(AgentFlowProperties.FlowConfig flow, Map<String, Object> flowMap) {
        String llmModelVal = str(flowMap, "llm-model", null);
        flow.setLlmModel(llmModelVal != null && !llmModelVal.isBlank() ? llmModelVal.trim() : null);

        // verifier-model (new key); fall back to legacy judging-model key for backward compatibility
        String verifierModelVal = str(flowMap, "verifier-model", str(flowMap, "judging-model", null));
        flow.setVerifierModel(verifierModelVal != null && !verifierModelVal.isBlank() ? verifierModelVal.trim() : null);
        // judgment-model (new key); fall back to legacy comparison-model key
        String judgmentModelVal = str(flowMap, "judgment-model", str(flowMap, "comparison-model", null));
        flow.setJudgmentModel(judgmentModelVal != null && !judgmentModelVal.isBlank() ? judgmentModelVal.trim() : null);
        flow.setJudgmentLimit(intVal(flowMap, "judgment-limit", 5));

        // judgment-mode (new key); fall back to legacy comparison-mode key
        String judgmentModeVal = str(flowMap, "judgment-mode", str(flowMap, "comparison-mode", "LLM"));
        flow.setJudgmentMode(judgmentModeVal != null && !judgmentModeVal.isBlank() ? judgmentModeVal.toUpperCase().trim() : "LLM");
        // judgment-script (new key); fall back to legacy comparison-script key
        String judgmentScriptVal = str(flowMap, "judgment-script", str(flowMap, "comparison-script", null));
        flow.setJudgmentScript(judgmentScriptVal != null && !judgmentScriptVal.isBlank() ? judgmentScriptVal : null);

        AgentFlowProperties.FlowConfig defaults = new AgentFlowProperties.FlowConfig();
        // verifier-prompt (new key); fall back to legacy judging-prompt key
        String verifierPromptVal = str(flowMap, "verifier-prompt", str(flowMap, "judging-prompt", null));
        flow.setVerifierPrompt(verifierPromptVal != null && !verifierPromptVal.isBlank() ? verifierPromptVal : defaults.getVerifierPrompt());
        // judgment-prompt (new key); fall back to legacy comparison-prompt key
        String judgmentPromptVal = str(flowMap, "judgment-prompt", str(flowMap, "comparison-prompt", null));
        flow.setJudgmentPrompt(judgmentPromptVal != null && !judgmentPromptVal.isBlank() ? judgmentPromptVal : defaults.getJudgmentPrompt());
    }

    private void parseLokiFields(AgentFlowProperties.FlowConfig flow, Map<String, Object> flowMap) {
        String lokiSeverityVal = str(flowMap, "loki-severity", "warn");
        flow.setLokiSeverity(lokiSeverityVal != null && !lokiSeverityVal.isBlank() ? lokiSeverityVal.toLowerCase().trim() : "warn");

        String lokiMessageVal = str(flowMap, "loki-message", null);
        flow.setLokiMessage(lokiMessageVal != null && !lokiMessageVal.isBlank() ? lokiMessageVal.trim() : null);

        flow.setLokiEntryPerSpan(Boolean.parseBoolean(str(flowMap, "loki-entry-per-span", "false")));
    }

    private void parseFlowTypeAndSource(AgentFlowProperties.FlowConfig flow, Map<String, Object> flowMap) {
        String sourceStr = str(flowMap, "source", "LOKI").toUpperCase();
        try {
            flow.setSource(AgentFlowProperties.DataSource.valueOf(sourceStr));
        } catch (IllegalArgumentException e) {
            flow.setSource(AgentFlowProperties.DataSource.LOKI);
        }

        String flowTypeStr = str(flowMap, "flow-type", "LLM").toUpperCase();
        try {
            flow.setFlowType(AgentFlowProperties.FlowType.valueOf(flowTypeStr));
        } catch (IllegalArgumentException e) {
            flow.setFlowType(AgentFlowProperties.FlowType.LLM);
        }

        String condLogicStr = str(flowMap, "condition-logic", "AND").toUpperCase();
        try {
            flow.setConditionLogic(AgentFlowProperties.ConditionLogic.valueOf(condLogicStr));
        } catch (IllegalArgumentException e) {
            flow.setConditionLogic(AgentFlowProperties.ConditionLogic.AND);
        }

        flow.setConditionAlertCooldownMinutes(intVal(flowMap, "condition-alert-cooldown-minutes", 15));
    }

    @SuppressWarnings("unchecked")
    private List<AgentFlowProperties.MetricCondition> parseConditions(Map<String, Object> flowMap) {
        List<Map<String, Object>> conditionsList = (List<Map<String, Object>>) flowMap.getOrDefault("conditions", new ArrayList<>());
        List<AgentFlowProperties.MetricCondition> conditions = new ArrayList<>();
        for (Map<String, Object> cond : conditionsList) {
            AgentFlowProperties.MetricCondition mc = new AgentFlowProperties.MetricCondition();
            mc.setName(str(cond, "name", DEFAULT_NAME_CONDITION));
            mc.setMetric(str(cond, "metric", ""));
            mc.setOperator(str(cond, "operator", ">"));
            mc.setThreshold(doubleVal(cond, "threshold", 0.0));
            mc.setSeverity(str(cond, "severity", "high"));
            mc.setDescription(str(cond, KEY_DESCRIPTION, ""));
            Object labelFilterObj = cond.get("label-filter");
            if (labelFilterObj instanceof Map<?, ?> lfMap) {
                Map<String, String> labelFilter = new LinkedHashMap<>();
                lfMap.forEach((k, v) -> labelFilter.put(String.valueOf(k), String.valueOf(v)));
                mc.setLabelFilter(labelFilter);
            }
            conditions.add(mc);
        }
        return conditions;
    }

    @SuppressWarnings("unchecked")
    private List<AgentFlowProperties.LogExclusion> parseLogExclusions(Map<String, Object> flowMap) {
        List<Map<String, Object>> exclusionList =
                (List<Map<String, Object>>) flowMap.getOrDefault("log-exclusions", new ArrayList<>());
        List<AgentFlowProperties.LogExclusion> exclusions = new ArrayList<>();
        for (Map<String, Object> ex : exclusionList) {
            AgentFlowProperties.LogExclusion exc = new AgentFlowProperties.LogExclusion();
            String matchStr = str(ex, "match", "contains").toLowerCase().trim();
            try {
                exc.setMatch(AgentFlowProperties.MatchType.valueOf(matchStr.toUpperCase()));
            } catch (IllegalArgumentException e) {
                exc.setMatch(AgentFlowProperties.MatchType.CONTAINS);
            }
            exc.setPattern(str(ex, "pattern", ""));
            exc.setReason(str(ex, "reason", ""));
            exclusions.add(exc);
        }
        return exclusions;
    }

    @SuppressWarnings("unchecked")
    private List<AgentFlowProperties.RegexPattern> parseRegexPatterns(Map<String, Object> flowMap) {
        List<Map<String, Object>> regexList = (List<Map<String, Object>>) flowMap.getOrDefault("regex-patterns", new ArrayList<>());
        List<AgentFlowProperties.RegexPattern> regexPatterns = new ArrayList<>();
        for (Map<String, Object> rp : regexList) {
            AgentFlowProperties.RegexPattern regexPattern = new AgentFlowProperties.RegexPattern();
            regexPattern.setName(str(rp, "name", DEFAULT_NAME_PATTERN));
            regexPattern.setPattern(str(rp, "pattern", ""));
            regexPattern.setSeverity(str(rp, "severity", "high"));
            regexPattern.setDescription(str(rp, KEY_DESCRIPTION, ""));
            regexPatterns.add(regexPattern);
        }
        return regexPatterns;
    }

    private static String str(Map<String, Object> map, String key, String defaultVal) {
        Object v = map.get(key);
        return v != null ? v.toString() : defaultVal;
    }

    private static int intVal(Map<String, Object> map, String key, int defaultVal) {
        Object v = map.get(key);
        if (v == null) return defaultVal;
        try { return Integer.parseInt(v.toString()); } catch (NumberFormatException e) { return defaultVal; }
    }

    private static double doubleVal(Map<String, Object> map, String key, double defaultVal) {
        Object v = map.get(key);
        if (v == null) return defaultVal;
        try { return Double.parseDouble(v.toString()); } catch (NumberFormatException e) { return defaultVal; }
    }

    /** Walk the cause chain to find the most specific error message (avoids bare path-only messages from NIO). */
    private static String rootCause(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        String msg = cause.getMessage();
        return (msg != null && !msg.isBlank()) ? cause.getClass().getSimpleName() + ": " + msg
                                               : t.getClass().getSimpleName() + ": " + t.getMessage();
    }

    private List<AgentFlowProperties.FlowConfig> mergeWithDuplicateSuffix(
            List<AgentFlowProperties.FlowConfig> existingFlows,
            List<AgentFlowProperties.FlowConfig> incomingFlows) {

        Set<String> usedNames = new LinkedHashSet<>();
        for (AgentFlowProperties.FlowConfig f : existingFlows) usedNames.add(f.getName());
        List<AgentFlowProperties.FlowConfig> merged = new ArrayList<>(existingFlows);
        for (AgentFlowProperties.FlowConfig f : incomingFlows) {
            String name = f.getName();
            if (usedNames.contains(name)) {
                int suffix = 1;
                String candidate;
                do { candidate = name + "-" + suffix++; } while (usedNames.contains(candidate));
                f.setName(candidate);
            }
            usedNames.add(f.getName());
            merged.add(f);
        }
        return merged;
    }
}
