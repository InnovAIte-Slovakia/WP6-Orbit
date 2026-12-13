package sk.innovaite.orbit.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import sk.innovaite.orbit.agents.AgentConfigService;
import sk.innovaite.orbit.agents.AgentFlowDto;
import sk.innovaite.orbit.agents.AgentFlowService;
import sk.innovaite.orbit.agents.AgentFlowService.FlowStats;
import sk.innovaite.orbit.agents.EnvironmentHealthSummary;
import sk.innovaite.orbit.agents.LlmTestJobService;
import sk.innovaite.orbit.agents.FlowExecution;
import sk.innovaite.orbit.monitoring.TempoJsonFilter;
import sk.innovaite.orbit.monitoring.TempoService;

import org.springframework.dao.DataAccessException;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import sk.innovaite.orbit.controller.dto.ConfigImportResponse;
import sk.innovaite.orbit.controller.dto.DeletionResponse;
import sk.innovaite.orbit.controller.dto.ErrorResponse;
import sk.innovaite.orbit.controller.dto.ExecutionResponse;
import sk.innovaite.orbit.controller.dto.GenericApiResponse;
import sk.innovaite.orbit.controller.dto.StatusResponse;

/**
 * REST controller for agent flow executions.
 *
 * <p>Endpoints:
 * <ul>
 *   <li>{@code GET /api/agents/executions}        – all recent executions (JSON)</li>
 *   <li>{@code GET /api/agents/executions/stream}  – SSE stream of new executions</li>
 *   <li>{@code GET /api/agents/flows}              – list of configured flow names</li>
 *   <li>{@code GET /api/agents/status}             – agent system status</li>
 * </ul>
 */
@Slf4j
@RestController
@RequestMapping("/api/agents")
@RequiredArgsConstructor
@Tag(name = "Agent Flows", description = "Manage and monitor AI agent flow executions and configuration")
public class AgentFlowController {

    private final AgentFlowService agentFlowService;
    private final AgentConfigService agentConfigService;
    private final TempoService tempoService;
    private final ObjectMapper objectMapper;
    private final LlmTestJobService llmTestJobService;

    // ── REST endpoints ────────────────────────────────────────────────────────

    @GetMapping("/executions")
    @Operation(
        summary = "Get all recent executions",
        description = "Returns all recent flow executions, newest first.",
        responses = @ApiResponse(responseCode = "200", description = "List of flow executions")
    )
    public List<FlowExecution> getAllExecutions() {
        return agentFlowService.getAllExecutions();
    }

    @GetMapping("/executions/{flowName}")
    @Operation(
        summary = "Get executions for a specific flow",
        description = "Returns recent executions filtered by flow name.",
        responses = @ApiResponse(responseCode = "200", description = "List of executions for the given flow")
    )
    public List<FlowExecution> getExecutionsForFlow(
            @Parameter(description = "Name of the agent flow", required = true)
            @PathVariable String flowName) {
        return agentFlowService.getExecutionsForFlow(flowName);
    }

    @GetMapping("/flows")
    @Operation(
        summary = "List configured flow names",
        description = "Returns the list of all configured agent flow names.",
        responses = @ApiResponse(responseCode = "200", description = "Array of flow name strings")
    )
    public List<String> getFlows() {
        return agentFlowService.getFlowNames();
    }

    @GetMapping("/status")
    @Operation(
        summary = "Agent system status",
        description = "Returns a summary of the agent system: enabled state, flow count, total executions, and config file path.",
        responses = @ApiResponse(
            responseCode = "200",
            description = "Agent status object",
            content = @Content(mediaType = "application/json", examples = @ExampleObject(value = """
                {
                  "enabled": true,
                  "flowCount": 3,
                  "flows": ["flow-a", "flow-b", "flow-c"],
                  "totalExecutions": 42,
                  "configFile": "/config/agents.yml"
                }
                """))
        )
    )
    public StatusResponse status() {
        List<String> flows = agentFlowService.getFlowNames();
        return StatusResponse.of(
                !flows.isEmpty(),
                flows.size(),
                flows,
                agentFlowService.getAllExecutions().size(),
                agentConfigService.getConfigFilePath()
        );
    }

    @PostMapping("/execute/{flowName}")
    @Operation(
        summary = "Execute a flow immediately",
        description = "Triggers an immediate (out-of-schedule) execution of the named flow. Returns immediately; the execution runs asynchronously and results appear via the SSE stream.",
        responses = {
            @ApiResponse(responseCode = "200", description = "Execution triggered"),
            @ApiResponse(responseCode = "404", description = "Flow not found or disabled")
        }
    )
    public ResponseEntity<ExecutionResponse> executeNow(
            @Parameter(description = "Name of the flow to execute immediately", required = true)
            @PathVariable String flowName) {
        try {
            agentFlowService.executeNow(flowName);
            return ResponseEntity.ok(ExecutionResponse.triggered(flowName,
                    String.format(MessageConstants.MSG_EXECUTION_TRIGGERED, flowName)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(404).body(ExecutionResponse.failed(flowName, e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to trigger execution for flow '{}': {}", flowName, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ExecutionResponse.failed(flowName,
                    MessageConstants.INTERNAL_ERROR_PREFIX + e.getMessage()));
        }
    }

    @GetMapping("/schedule")
    @Operation(
        summary = "Next scheduled execution times",
        description = "Returns the next scheduled execution time (epoch millis) per flow. Used by the frontend to display a countdown.",
        responses = @ApiResponse(
            responseCode = "200",
            description = "Map of flow name → next run epoch millis",
            content = @Content(mediaType = "application/json", examples = @ExampleObject(value = """
                { "flow-a": 1700000060000, "flow-b": 1700000120000 }
                """))
        )
    )
    public Map<String, Long> schedule() {
        return agentFlowService.getFlowSchedule();
    }

    @GetMapping("/flow-stats")
    @Operation(
        summary = "Per-flow execution statistics",
        description = """
            Returns aggregated execution statistics for every configured agent flow.
            Includes cumulative ok/anomaly/error/no-logs counts, total Loki pushes,
            and a rolling calls-per-minute rate for the last 60 seconds.
            Computed in-memory — no database required.
            """,
        responses = @ApiResponse(responseCode = "200", description = "List of per-flow statistics")
    )
    public List<FlowStats> flowStats() {
        return agentFlowService.getFlowStats();
    }

    @GetMapping("/environment-summary")
    @Operation(
        summary = "Environment health summary",
        description = """
            Returns the in-memory environment health summary aggregated from all enabled flows.
            Includes vitality score, state, trend, anomaly/error rates, etc.
            Computed on-the-fly from the ring-buffer – no database required.
            """,
        responses = @ApiResponse(responseCode = "200", description = "Environment health summary object")
    )
    public EnvironmentHealthSummary environmentSummary() {
        return agentFlowService.getEnvironmentSummary();
    }

    // ── Config editor endpoints ───────────────────────────────────────────────

    @GetMapping(value = "/config", produces = MediaType.TEXT_PLAIN_VALUE)
    @Operation(
        summary = "Get current agents.yml",
        description = "Returns the current agents.yml configuration as plain text. Used by the UI editor.",
        responses = @ApiResponse(responseCode = "200", description = "YAML configuration text")
    )
    public ResponseEntity<String> getConfig() {
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_PLAIN)
                .body(agentConfigService.getCurrentYaml());
    }

    @GetMapping(value = "/config/export", produces = MediaType.TEXT_PLAIN_VALUE)
    @Operation(
        summary = "Export selected flows as YAML",
        description = "Exports a subset of flows as YAML. Pass a comma-separated list of flow names in the `names` query parameter. If omitted, all flows are exported.",
        responses = @ApiResponse(responseCode = "200", description = "YAML text of selected flows")
    )
    public ResponseEntity<String> exportSelected(
            @Parameter(description = "Comma-separated list of flow names to export (optional – omit for all)")
            @RequestParam(required = false) List<String> names) {
        Set<String> nameSet = (names != null && !names.isEmpty()) ? Set.copyOf(names) : Set.of();
        String yaml = agentConfigService.exportSelectedFlows(nameSet);
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_PLAIN)
                .body(yaml);
    }

    @PutMapping(value = "/config", consumes = MediaType.TEXT_PLAIN_VALUE)
    @Operation(
        summary = "Apply new agents.yml configuration",
        description = """
            Parses the submitted YAML, persists it to the external config file, and reloads all flows.

            **Import modes** (query param `mode`):
            - `REWRITE` *(default)* – replace all existing flows with the submitted ones
            - `DUPLICATE` – add submitted flows alongside existing ones (rename on conflict)
            - `CLEAR_FIRST` – delete all existing flows, then apply the submitted ones
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Configuration applied successfully"),
            @ApiResponse(responseCode = "400", description = "Invalid YAML"),
            @ApiResponse(responseCode = "500", description = "Internal error")
        }
    )
    public ResponseEntity<ConfigImportResponse> applyConfig(
            @org.springframework.web.bind.annotation.RequestBody String yaml,
            @Parameter(description = "Import mode: REWRITE | DUPLICATE | CLEAR_FIRST")
            @RequestParam(required = false, defaultValue = "REWRITE") String mode) {
        try {
            AgentConfigService.ImportMode importMode = resolveImportMode(mode);

            int flowCount;
            if (importMode == AgentConfigService.ImportMode.REWRITE
                    && agentConfigService.getAllFlows().isEmpty()) {
                agentConfigService.applyYaml(yaml);
                flowCount = agentFlowService.getFlowNames().size();
            } else {
                flowCount = agentConfigService.applyYamlWithMode(yaml, importMode);
            }

            return ResponseEntity.ok(ConfigImportResponse.success(
                    MessageConstants.MSG_CONFIG_APPLIED,
                    flowCount,
                    agentConfigService.getConfigFilePath(),
                    importMode.name()
            ));
        } catch (IllegalArgumentException e) {
            log.warn("Invalid agent config submitted: {}", e.getMessage());
            return ResponseEntity.badRequest().body(ConfigImportResponse.error(
                    MessageConstants.INVALID_YAML_PREFIX + e.getMessage()
            ));
        } catch (Exception e) {
            log.error("Failed to apply agent config: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ConfigImportResponse.error(
                    MessageConstants.INTERNAL_ERROR_PREFIX + e.getMessage()
            ));
        }
    }

    @PostMapping(value = "/config/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(
        summary = "Import agents.yml from file upload",
        description = "Accepts a multipart file upload of an agents.yml file, validates it, persists it, and reloads all flows.",
        responses = {
            @ApiResponse(responseCode = "200", description = "File imported successfully"),
            @ApiResponse(responseCode = "400", description = "Empty file, wrong extension, or invalid YAML"),
            @ApiResponse(responseCode = "500", description = "Internal error")
        }
    )
    public ResponseEntity<ConfigImportResponse> importConfig(
            @Parameter(description = "The agents.yml file to import (multipart/form-data, field name: file)")
            @RequestParam("file") MultipartFile file) {
        if (file.isEmpty()) {
            return ResponseEntity.badRequest().body(ConfigImportResponse.error(
                    MessageConstants.MSG_UPLOADED_FILE_EMPTY
            ));
        }
        String originalFilename = file.getOriginalFilename();
        if (originalFilename != null && !originalFilename.endsWith(".yml") && !originalFilename.endsWith(".yaml")) {
            return ResponseEntity.badRequest().body(ConfigImportResponse.error(
                    MessageConstants.MSG_ONLY_YAML_ACCEPTED
            ));
        }
        try {
            String yaml = new String(file.getBytes(), StandardCharsets.UTF_8);
            agentConfigService.applyYaml(yaml);
            log.info("Agent config imported from uploaded file '{}': {} flows",
                    originalFilename, agentFlowService.getFlowNames().size());
            return ResponseEntity.ok(ConfigImportResponse.success(
                    MessageConstants.MSG_CONFIG_IMPORTED,
                    agentFlowService.getFlowNames().size(),
                    agentConfigService.getConfigFilePath(),
                    "REWRITE",
                    originalFilename != null ? originalFilename : "unknown"
            ));
        } catch (IllegalArgumentException e) {
            log.warn("Invalid YAML in imported file '{}': {}", originalFilename, e.getMessage());
            return ResponseEntity.badRequest().body(ConfigImportResponse.error(
                    MessageConstants.INVALID_YAML_PREFIX + e.getMessage()
            ));
        } catch (Exception e) {
            log.error("Failed to import agent config from '{}': {}", originalFilename, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ConfigImportResponse.error(
                    MessageConstants.INTERNAL_ERROR_PREFIX + e.getMessage()
            ));
        }
    }

    @PostMapping(value = "/config/preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @Operation(
        summary = "Preview agents.yml without applying",
        description = "Parses and validates the uploaded YAML file and returns the list of flows that would be loaded, without persisting any changes.",
        responses = {
            @ApiResponse(responseCode = "200", description = "Preview result with flow list"),
            @ApiResponse(responseCode = "400", description = "Empty file, wrong extension, or invalid YAML"),
            @ApiResponse(responseCode = "500", description = "Internal error")
        }
    )
    public ResponseEntity<GenericApiResponse> previewConfig(
            @Parameter(description = "The agents.yml file to preview (multipart/form-data, field name: file)")
            @RequestParam("file") MultipartFile file) {
        if (file.isEmpty()) {
            return ResponseEntity.badRequest().body(GenericApiResponse.error(
                    MessageConstants.MSG_UPLOADED_FILE_EMPTY
            ));
        }
        String originalFilename = file.getOriginalFilename();
        if (originalFilename != null && !originalFilename.endsWith(".yml") && !originalFilename.endsWith(".yaml")) {
            return ResponseEntity.badRequest().body(GenericApiResponse.error(
                    MessageConstants.MSG_ONLY_YAML_ACCEPTED
            ));
        }
        try {
            String yaml = new String(file.getBytes(), StandardCharsets.UTF_8);
            List<AgentFlowDto> flows = agentConfigService.previewYaml(yaml);
            return ResponseEntity.ok(GenericApiResponse.success(
                    "Preview loaded",
                    java.util.Map.of(
                            MessageConstants.YAML, yaml,
                            MessageConstants.FLOW_COUNT, flows.size(),
                            MessageConstants.FLOWS, flows,
                            MessageConstants.FILENAME, originalFilename != null ? originalFilename : "unknown"
                    )
            ));
        } catch (IllegalArgumentException e) {
            log.warn("Invalid YAML in preview file '{}': {}", originalFilename, e.getMessage());
            return ResponseEntity.badRequest().body(GenericApiResponse.error(
                    MessageConstants.INVALID_YAML_PREFIX + e.getMessage()
            ));
        } catch (Exception e) {
            log.error("Failed to preview agent config from '{}': {}", originalFilename, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(GenericApiResponse.error(
                    MessageConstants.INTERNAL_ERROR_PREFIX + e.getMessage()
            ));
        }
    }

    // ── Flow group CRUD endpoints ─────────────────────────────────────────────

    @GetMapping("/manage/groups")
    @Operation(
        summary = "List all flow groups",
        description = "Returns all configured flow groups as structured JSON objects.",
        responses = @ApiResponse(responseCode = "200", description = "Array of FlowGroupDto objects")
    )
    public ResponseEntity<List<AgentFlowDto.FlowGroupDto>> listGroups() {
        return ResponseEntity.ok(agentConfigService.getAllGroups());
    }

    @PostMapping("/manage/groups")
    @Operation(
        summary = "Create a new flow group",
        responses = {
            @ApiResponse(responseCode = "200", description = "Group created"),
            @ApiResponse(responseCode = "400", description = "Validation error")
        }
    )
    public ResponseEntity<?> createGroup(
            @org.springframework.web.bind.annotation.RequestBody AgentFlowDto.FlowGroupDto dto) {
        try {
            AgentFlowDto.FlowGroupDto created = agentConfigService.createGroup(dto);
            return ResponseEntity.ok(created);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to create group: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ErrorResponse.of(e.getMessage()));
        }
    }

    @PutMapping("/manage/groups/{name}")
    @Operation(
        summary = "Update an existing flow group",
        responses = {
            @ApiResponse(responseCode = "200", description = "Group updated"),
            @ApiResponse(responseCode = "400", description = "Validation error"),
            @ApiResponse(responseCode = "404", description = "Group not found")
        }
    )
    public ResponseEntity<?> updateGroup(
            @Parameter(description = "Group name to update", required = true)
            @PathVariable String name,
            @org.springframework.web.bind.annotation.RequestBody AgentFlowDto.FlowGroupDto dto) {
        try {
            AgentFlowDto.FlowGroupDto updated = agentConfigService.updateGroup(name, dto);
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to update group '{}': {}", name, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ErrorResponse.of(e.getMessage()));
        }
    }

    @DeleteMapping("/manage/groups/{name}")
    @Operation(
        summary = "Delete a flow group by name",
        description = "Deletes the group. Flows that were in this group become ungrouped (their group field is cleared).",
        responses = {
            @ApiResponse(responseCode = "200", description = "Group deleted"),
            @ApiResponse(responseCode = "400", description = "Group not found"),
            @ApiResponse(responseCode = "500", description = "Internal error")
        }
    )
    public ResponseEntity<?> deleteGroup(
            @Parameter(description = "Group name to delete", required = true)
            @PathVariable String name) {
        try {
            agentConfigService.deleteGroup(name);
            return ResponseEntity.ok(DeletionResponse.deleted(name, "Group '" + name + "' deleted successfully"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to delete group '{}': {}", name, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ErrorResponse.of(e.getMessage()));
        }
    }

    // ── Flow management CRUD endpoints ────────────────────────────────────────

    @GetMapping("/manage/flows")
    @Operation(
        summary = "List all flows (structured JSON)",
        description = "Returns all configured flows as structured JSON objects for the management UI.",
        responses = @ApiResponse(responseCode = "200", description = "Array of AgentFlowDto objects")
    )
    public ResponseEntity<List<AgentFlowDto>> listFlows() {
        return ResponseEntity.ok(agentConfigService.getAllFlows());
    }

    @GetMapping("/manage/flows/{name}")
    @Operation(
        summary = "Get a single flow by name",
        responses = {
            @ApiResponse(responseCode = "200", description = "Flow found"),
            @ApiResponse(responseCode = "404", description = "Flow not found")
        }
    )
    public ResponseEntity<?> getFlow(
            @Parameter(description = "Flow name", required = true)
            @PathVariable String name) {
        return agentConfigService.getFlow(name)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElse(ResponseEntity.notFound().build());
    }

    @PostMapping("/manage/flows")
    @Operation(
        summary = "Create a new flow",
        responses = {
            @ApiResponse(responseCode = "200", description = "Flow created"),
            @ApiResponse(responseCode = "400", description = "Validation error"),
            @ApiResponse(responseCode = "500", description = "Internal error")
        }
    )
    public ResponseEntity<?> createFlow(
            @org.springframework.web.bind.annotation.RequestBody AgentFlowDto dto) {
        try {
            AgentFlowDto created = agentConfigService.createFlow(dto);
            return ResponseEntity.ok(created);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to create flow: {}", e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ErrorResponse.of(e.getMessage()));
        }
    }

    @PutMapping("/manage/flows/{name}")
    @Operation(
        summary = "Update an existing flow",
        responses = {
            @ApiResponse(responseCode = "200", description = "Flow updated"),
            @ApiResponse(responseCode = "400", description = "Validation error"),
            @ApiResponse(responseCode = "500", description = "Internal error")
        }
    )
    public ResponseEntity<?> updateFlow(
            @Parameter(description = "Flow name to update", required = true)
            @PathVariable String name,
            @org.springframework.web.bind.annotation.RequestBody AgentFlowDto dto) {
        try {
            AgentFlowDto updated = agentConfigService.updateFlow(name, dto);
            return ResponseEntity.ok(updated);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to update flow '{}': {}", name, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ErrorResponse.of(e.getMessage()));
        }
    }

    /**
     * Test a JSON path filter against a real Tempo span.
     *
     * <p>Requires {@code traceId} + {@code spanId}. Fetches the full OTel trace via
     * {@code GET /api/traces/{traceId}}, extracts the specific span (matching hex spanId
     * against the base64 spanId stored in the trace), and applies the filter to just that
     * span's JSON — exactly what the agent flow does per-span at runtime.
     *
     * <p>Both traceId and spanId are visible in Grafana's "Table Format = Spans" view.
     *
     * <p>Request body (JSON):
     * <pre>
     * {
     *   "traceId": "bb6a702cb7c72980297f0466da0a9809",
     *   "spanId":  "569d0a2629e235d8",
     *   "jsonFilter": "**.attributes[key=sydafa.rules.*]"
     * }
     * </pre>
     *
     * <p>Response (JSON):
     * <pre>
     * {
     *   "traceId": "bb6a702cb7c72980297f0466da0a9809",
     *   "spanId":  "569d0a2629e235d8",
     *   "jsonFilter": "...",
     *   "filteredJson": "{ ... }",
     *   "originalSizeBytes": 12345,
     *   "filteredSizeBytes": 678,
     *   "filterActive": true,
     *   "reductionPercent": 94
     * }
     * </pre>
     */
    @PostMapping("/manage/tempo/test-json-filter")
    @Operation(
        summary = "Test Tempo JSON path filter",
        description = """
            Fetches a Tempo trace by traceId, extracts the specific span by spanId (hex),
            applies the dot-path glob filter patterns (jsonFilter), and returns the filtered
            JSON that would be sent to the LLM per-span at runtime.
            Both traceId and spanId are visible in Grafana Explore → Tempo → Table Format = Spans.

            Pattern syntax:
            - * matches any single path segment (no dots)
            - ** matches any sequence of segments (including dots)
            - ? matches any single character (no dot)
            - path[field=glob] filters array elements by a sibling field value

            Examples:
            - **.attributes[key=sydafa.rules.*]
            - **.attributes
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Filter test result with filtered JSON"),
            @ApiResponse(responseCode = "400", description = "Missing traceId or spanId"),
            @ApiResponse(responseCode = "404", description = "Trace or span not found in Tempo")
        }
    )
    public ResponseEntity<?> testJsonFilter(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> body) {

        String traceId    = body != null ? body.get("traceId")    : null;
        String spanId     = body != null ? body.get("spanId")     : null;
        String jsonFilter = body != null ? body.getOrDefault("jsonFilter", "") : "";

        if (traceId == null || traceId.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(MessageConstants.MSG_TRACE_ID_REQUIRED));
        }
        if (spanId == null || spanId.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(MessageConstants.MSG_SPAN_ID_REQUIRED));
        }

        // Fetch the trace and extract the specific span by hex spanId (converted to base64 for matching)
        String rawJson = tempoService.fetchRawSpan(traceId.trim(), spanId.trim());
        if (rawJson == null || rawJson.isBlank()) {
            return ResponseEntity.status(404).body(ErrorResponse.of(
                    "Span '" + spanId.trim() + "' not found in trace '" + traceId.trim()
                            + "'. Check that both traceId and spanId are correct."
            ));
        }

        var patterns = TempoJsonFilter.parsePatterns(jsonFilter);
        boolean filterActive = !patterns.isEmpty();
        String filteredJson = filterActive ? TempoJsonFilter.applyFilter(rawJson, patterns) : rawJson;

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("traceId", traceId.trim());
        result.put("spanId", spanId.trim());
        result.put("jsonFilter", jsonFilter);
        result.put("filteredJson", filteredJson);
        result.put("originalSizeBytes", rawJson.length());
        result.put("filteredSizeBytes", filteredJson.length());
        result.put("filterActive", filterActive);
        result.put("reductionPercent", !rawJson.isEmpty()
                ? Math.round(100.0 * (1.0 - (double) filteredJson.length() / rawJson.length()))
                : 0);

        return ResponseEntity.ok(result);
    }

    /**
     * Run a live Tempo query and return the first matching trace ID + span ID.
     *
     * <p>Useful for the "Test JSON Filter" UI when the user doesn't know the exact IDs.
     * Accepts an optional TraceQL query and an optional time range (ISO-8601 strings).
     *
     * <p>Request body (JSON):
     * <pre>
     * {
     *   "traceqlQuery": "{resource.service.name=\"my-service\"}",  // optional
     *   "fromIso": "2026-06-10T10:00:00Z",                        // optional
     *   "toIso":   "2026-06-10T11:00:00Z"                         // optional, blank = now
     * }
     * </pre>
     *
     * <p>Response (JSON):
     * <pre>
     * { "traceId": "bb6a702cb7c72980297f0466da0a9809", "spanId": "569d0a2629e235d8" }
     * </pre>
     * or {@code 404} when no matching trace/span was found.
     */
    @PostMapping("/manage/tempo/find-first-span")
    @Operation(
        summary = "Find first Tempo trace+span matching a live query",
        description = """
            Runs a live Tempo search with an optional TraceQL query and time range,
            and returns the first matching traceId + spanId.
            Use this when you don't know the exact IDs for the JSON filter tester.
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "First matching trace and span IDs"),
            @ApiResponse(responseCode = "404", description = "No matching trace/span found in Tempo")
        }
    )
    public ResponseEntity<?> findFirstTempoSpan(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> body) {

        // body values may be null when the frontend sends JSON null (not omitted)
        String traceqlQuery = body != null ? body.get("traceqlQuery") : null;
        String fromIso      = body != null ? body.get("fromIso")      : null;
        String toIso        = body != null ? body.get("toIso")        : null;

        // Treat null and blank the same way
        if (traceqlQuery == null) traceqlQuery = "";
        if (fromIso      == null) fromIso      = "";
        if (toIso        == null) toIso        = "";

        Instant from = null;
        Instant to   = null;
        try {
            if (!fromIso.isBlank()) from = Instant.parse(fromIso.trim());
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(String.format(MessageConstants.MSG_INVALID_FROM_ISO, fromIso)));
        }
        try {
            if (!toIso.isBlank()) to = Instant.parse(toIso.trim());
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(String.format(MessageConstants.MSG_INVALID_TO_ISO, toIso)));
        }

        Map<String, String> result = tempoService.findFirstSpan(
                traceqlQuery.isBlank() ? null : traceqlQuery.trim(), from, to);

        if (result.isEmpty()) {
            return ResponseEntity.status(404).body(ErrorResponse.of(MessageConstants.MSG_NO_TRACE_SPAN_FOUND));
        }
        return ResponseEntity.ok(result);
    }

    @DeleteMapping("/manage/flows/{name}")
    @Operation(
        summary = "Delete a flow by name",
        responses = {
            @ApiResponse(responseCode = "200", description = "Flow deleted"),
            @ApiResponse(responseCode = "400", description = "Flow not found"),
            @ApiResponse(responseCode = "500", description = "Internal error")
        }
    )
    public ResponseEntity<?> deleteFlow(
            @Parameter(description = "Flow name to delete", required = true)
            @PathVariable String name) {
        try {
            agentConfigService.deleteFlow(name);
            return ResponseEntity.ok(DeletionResponse.deleted(name, "Flow '" + name + "' deleted successfully"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to delete flow '{}': {}", name, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ErrorResponse.of(e.getMessage()));
        }
    }

    // ── Single-flow YAML editor endpoints ────────────────────────────────────

    @GetMapping(value = "/manage/flows/{name}/yaml", produces = MediaType.TEXT_PLAIN_VALUE)
    @Operation(
        summary = "Get a single flow as scoped YAML",
        description = """
            Returns the YAML representation of a single flow, scoped to only that flow
            (i.e. agents.flows contains exactly one entry). A header comment is prepended
            to orient the user. Used by the 'Manage as YAML' editor in the flow edit card.
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Scoped YAML for the flow"),
            @ApiResponse(responseCode = "404", description = "Flow not found")
        }
    )
    public ResponseEntity<String> getFlowYaml(
            @Parameter(description = "Flow name", required = true)
            @PathVariable String name) {
        return agentConfigService.getFlowYaml(name)
                .<ResponseEntity<String>>map(yaml -> ResponseEntity.ok()
                        .contentType(MediaType.TEXT_PLAIN)
                        .body(yaml))
                .orElse(ResponseEntity.notFound().build());
    }

    @PutMapping(value = "/manage/flows/{name}/yaml", consumes = MediaType.TEXT_PLAIN_VALUE)
    @Operation(
        summary = "Save a single flow from scoped YAML",
        description = """
            Accepts the scoped YAML produced by GET /manage/flows/{name}/yaml (edited by the user),
            parses the single flow, validates that the flow name has not been changed
            (name changes are not allowed via this endpoint), and persists the updated flow.
            Works correctly in both GIT and RUNTIME_PERSISTENCE modes.
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Flow saved successfully"),
            @ApiResponse(responseCode = "400", description = "Invalid YAML or name mismatch"),
            @ApiResponse(responseCode = "500", description = "Persistence error")
        }
    )
    public ResponseEntity<?> saveFlowYaml(
            @Parameter(description = "Flow name (must match the name field inside the YAML)", required = true)
            @PathVariable String name,
            @org.springframework.web.bind.annotation.RequestBody String yaml) {
        try {
            agentConfigService.updateFlowFromYaml(name, yaml);
            return ResponseEntity.ok(ConfigImportResponse.success(
                    "Flow \"" + name + "\" saved from YAML editor",
                    agentFlowService.getFlowNames().size(),
                    agentConfigService.getConfigFilePath(),
                    "REWRITE",
                    name + ".yaml"
            ));
        } catch (IllegalArgumentException e) {
            log.warn("Invalid YAML submitted for flow '{}': {}", name, e.getMessage());
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        } catch (Exception e) {
            log.error("Failed to save flow '{}' from YAML editor: {}", name, e.getMessage(), e);
            return ResponseEntity.internalServerError().body(ErrorResponse.of(e.getMessage()));
        }
    }

    // ── SSE stream ────────────────────────────────────────────────────────────

    @GetMapping(value = "/executions/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @Operation(
        summary = "SSE stream of flow executions",
        description = """
            Server-Sent Events endpoint that pushes new `FlowExecution` events to the frontend
            as they are produced by the agent flow scheduler.

            On connect, the last 20 executions are immediately sent so the dashboard
            can populate without waiting for the next cycle.

            **Event name:** `execution`
            **Data:** JSON-serialised `FlowExecution` object
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter streamExecutions() {
        SseEmitter emitter = new SseEmitter(0L); // no timeout

        // Use a wrapper so we can remove the exact listener instance
        AgentFlowService.FlowExecutionListener[] listenerRef = new AgentFlowService.FlowExecutionListener[1];
        listenerRef[0] = execution -> {
            try {
                String json = objectMapper.writeValueAsString(execution);
                emitter.send(SseEmitter.event()
                        .name("execution")
                        .data(json));
            } catch (IOException e) {
                log.debug("SSE client disconnected");
                agentFlowService.removeListener(listenerRef[0]);
            } catch (Exception e) {
                log.warn("Failed to serialize flow execution: {}", e.getMessage());
            }
        };

        agentFlowService.addListener(listenerRef[0]);

        emitter.onCompletion(() -> agentFlowService.removeListener(listenerRef[0]));
        emitter.onTimeout(() -> agentFlowService.removeListener(listenerRef[0]));
        emitter.onError(e -> agentFlowService.removeListener(listenerRef[0]));

        // Send recent executions immediately on connect
        List<FlowExecution> recent = agentFlowService.getAllExecutions();
        int toSend = Math.min(recent.size(), 20);
        for (int i = toSend - 1; i >= 0; i--) {
            try {
                String json = objectMapper.writeValueAsString(recent.get(i));
                emitter.send(SseEmitter.event()
                        .name("execution")
                        .data(json));
            } catch (IOException e) {
                log.debug("SSE initial send failed: {}", e.getMessage());
                break;
            } catch (Exception e) {
                log.warn("Failed to serialize initial execution: {}", e.getMessage());
            }
        }

        return emitter;
    }

    // ── LLM log sample fetch endpoint ────────────────────────────────────────

    /**
     * Fetch one sample row from orbit_llm_logs matching a SQL WHERE clause.
     * Returns the request_payload and response_payload as pretty-printed JSON.
     * Used by the UI "Execute Query" button to auto-populate test inputs.
     *
     * <p>Error responses:
     * <ul>
     *   <li>400 – WHERE clause contains a forbidden keyword (e.g. DROP, DELETE, semicolon)</li>
     *   <li>400 – WHERE clause has invalid SQL syntax (PostgreSQL error forwarded)</li>
     *   <li>404 – query executed successfully but no matching row was found</li>
     * </ul>
     */
    @PostMapping("/manage/llm-log/fetch-sample")
    @Operation(
        summary = "Fetch a sample LLM log row",
        description = """
            Runs a query against orbit_llm_logs with the given optional SQL WHERE clause
            and returns the request_payload and response_payload of the first matching row
            as pretty-printed JSON strings, ready to paste into the test panel.
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Sample row found"),
            @ApiResponse(responseCode = "400", description = "Forbidden keyword or invalid SQL syntax in WHERE clause"),
            @ApiResponse(responseCode = "404", description = "No matching row found")
        }
    )
    public ResponseEntity<?> fetchLlmLogSample(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> body) {
        String sqlWhereClause = body.getOrDefault("sqlWhereClause", "");
        int lookbackDays = 7;
        try {
            lookbackDays = Integer.parseInt(body.getOrDefault("lookbackDays", "7"));
        } catch (NumberFormatException e) {
            log.warn("Invalid 'lookbackDays' value '{}'; defaulting to {}", body.get("lookbackDays"), lookbackDays, e);
        }
        if (lookbackDays <= 0) lookbackDays = 7;
        try {
            Map<String, Object> result = agentFlowService.fetchLlmLogSample(sqlWhereClause, lookbackDays);
            if (!result.containsKey("requestId")) {
                // No row found — return 404 but include executedSql so the UI can show it
                Map<String, Object> notFound = new LinkedHashMap<>(result);
                notFound.put(MessageConstants.ERROR, MessageConstants.ERROR);
                notFound.put("message", MessageConstants.MSG_NO_MATCHING_ROW);
                return ResponseEntity.status(404).body(notFound);
            }
            return ResponseEntity.ok(result);
        } catch (IllegalArgumentException e) {
            // Forbidden keyword detected by buildExtraWhere — tell the user exactly which one
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        } catch (DataAccessException e) {
            Throwable cause = e.getMostSpecificCause();
            String rawMsg = cause.getMessage();
            // Connectivity failures (timeout, host unreachable, auth) are not SQL problems
            if (cause instanceof SocketTimeoutException
                    || cause instanceof ConnectException
                    || cause instanceof UnknownHostException
                    || (rawMsg != null && rawMsg.toLowerCase().contains("connect"))) {
                return ResponseEntity.status(503).body(ErrorResponse.of(MessageConstants.MSG_DB_UNREACHABLE + rawMsg));
            }
            // True SQL syntax / semantic errors from PostgreSQL
            return ResponseEntity.badRequest().body(ErrorResponse.of(MessageConstants.MSG_SQL_SYNTAX_ERROR + rawMsg));
        }
    }

    // ── Verifier test endpoint ────────────────────────────────────────────────

    /**
     * Run a single verifier LLM call with a fully-resolved prompt and optional model override.
     * Used by the UI editor "Verifier Test" button to preview the verifier model response
     * without triggering a full agent flow execution.
     */
    @PostMapping("/manage/verifier/run-single")
    @Operation(
        summary = "Run a single verifier LLM call",
        description = """
            Sends the provided prompt to the verifier model and returns the model's response text.
            The prompt must already have placeholders substituted (e.g. {request} replaced with actual content).
            If verifierModel is null or blank, the global active model is used.
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Verifier response returned"),
            @ApiResponse(responseCode = "400", description = "Prompt is empty"),
            @ApiResponse(responseCode = "500", description = "LLM call failed")
        }
    )
    public ResponseEntity<?> runSingleVerifier(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> body) {
        String verifierPrompt = body.getOrDefault("verifierPrompt", "").trim();
        String verifierModel  = body.getOrDefault("verifierModel", null);
        if (verifierModel != null && verifierModel.isBlank()) verifierModel = null;

        if (verifierPrompt.isEmpty()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of("verifierPrompt is required"));
        }

        Map<String, Object> result = agentFlowService.runSingleVerifier(verifierPrompt, verifierModel);
        if (result.containsKey(MessageConstants.ERROR)) {
            return ResponseEntity.internalServerError().body(ErrorResponse.of((String) result.get(MessageConstants.ERROR)));
        }
        return ResponseEntity.ok(result);
    }

    // ── LLM judgment single-call test endpoint ───────────────────────────────

    /**
     * Run a single LLM judgment call with a prompt template and two response strings.
     * Used by the UI editor "LLM Judgement Test" button to preview the judgment model
     * response without triggering a full agent flow execution.
     *
     * <p>The judgment prompt template may contain these placeholders:
     * {@code {request}}, {@code {originalResponse}}, {@code {verifierResponse}}, {@code {caseIndex}}.
     */
    @PostMapping("/manage/judgment/run-single")
    @Operation(
        summary = "Run a single LLM judgment call",
        description = """
            Resolves placeholders in the judgment prompt template
            ({request}, {originalResponse}, {verifierResponse}, {caseIndex})
            and sends it to the judgment model (falling back to the verifier model or the global active model).
            Returns similarity_percentage, judgment ("OK"/"FAILURE"), reason, rawOutput, and modelUsed.
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Judgment response returned"),
            @ApiResponse(responseCode = "400", description = "Prompt template is empty"),
            @ApiResponse(responseCode = "500", description = "LLM call failed")
        }
    )
    public ResponseEntity<?> runSingleJudgment(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> body) {
        String judgmentPrompt    = body.getOrDefault("judgmentPrompt", "").trim();
        String judgmentModel     = body.getOrDefault("judgmentModel", null);
        String verifierModel     = body.getOrDefault("verifierModel", null);
        String originalResponse  = body.getOrDefault("originalResponse", "");
        String verifierResponse  = body.getOrDefault("verifierResponse", "");
        String rawRequest        = body.getOrDefault("rawRequest", "{}");

        if (judgmentModel  != null && judgmentModel.isBlank())  judgmentModel  = null;
        if (verifierModel  != null && verifierModel.isBlank())  verifierModel  = null;

        if (judgmentPrompt.isEmpty()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of("judgmentPrompt is required"));
        }

        Map<String, Object> result = agentFlowService.runSingleJudgment(
                judgmentPrompt, judgmentModel, verifierModel, originalResponse, verifierResponse, rawRequest);

        if (result.containsKey(MessageConstants.ERROR)) {
            return ResponseEntity.internalServerError()
                    .body(ErrorResponse.of((String) result.get(MessageConstants.ERROR)));
        }
        return ResponseEntity.ok(result);
    }

    // ── Async LLM test jobs (verifier / judgment) ─────────────────────────────
    // A single LLM call can run for many minutes, longer than the idle timeout of reverse
    // proxies in front of the backend (504 after ~60 s). These endpoints return a job id at
    // once; the UI polls GET /manage/llm-test-jobs/{jobId} until the job is DONE or FAILED.

    @PostMapping("/manage/verifier/run-single/async")
    @Operation(
        summary = "Start a single verifier LLM call in the background",
        description = "Same body as /manage/verifier/run-single. Returns a jobId to poll at /manage/llm-test-jobs/{jobId}.",
        responses = {
            @ApiResponse(responseCode = "202", description = "Job accepted"),
            @ApiResponse(responseCode = "400", description = "Prompt is empty")
        }
    )
    public ResponseEntity<?> runSingleVerifierAsync(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> body) {
        String verifierPrompt = body.getOrDefault("verifierPrompt", "").trim();
        String verifierModel  = body.getOrDefault("verifierModel", null);
        if (verifierModel != null && verifierModel.isBlank()) verifierModel = null;

        if (verifierPrompt.isEmpty()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of("verifierPrompt is required"));
        }

        final String model = verifierModel;
        String jobId = llmTestJobService.submit(() -> agentFlowService.runSingleVerifier(verifierPrompt, model));
        return ResponseEntity.accepted().body(Map.of("jobId", jobId));
    }

    @PostMapping("/manage/judgment/run-single/async")
    @Operation(
        summary = "Start a single LLM judgment call in the background",
        description = "Same body as /manage/judgment/run-single. Returns a jobId to poll at /manage/llm-test-jobs/{jobId}.",
        responses = {
            @ApiResponse(responseCode = "202", description = "Job accepted"),
            @ApiResponse(responseCode = "400", description = "Prompt template is empty")
        }
    )
    public ResponseEntity<?> runSingleJudgmentAsync(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> body) {
        String judgmentPrompt    = body.getOrDefault("judgmentPrompt", "").trim();
        String judgmentModel     = body.getOrDefault("judgmentModel", null);
        String verifierModel     = body.getOrDefault("verifierModel", null);
        String originalResponse  = body.getOrDefault("originalResponse", "");
        String verifierResponse  = body.getOrDefault("verifierResponse", "");
        String rawRequest        = body.getOrDefault("rawRequest", "{}");

        if (judgmentModel != null && judgmentModel.isBlank()) judgmentModel = null;
        if (verifierModel != null && verifierModel.isBlank()) verifierModel = null;

        if (judgmentPrompt.isEmpty()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of("judgmentPrompt is required"));
        }

        final String jModel = judgmentModel;
        final String vModel = verifierModel;
        String jobId = llmTestJobService.submit(() -> agentFlowService.runSingleJudgment(
                judgmentPrompt, jModel, vModel, originalResponse, verifierResponse, rawRequest));
        return ResponseEntity.accepted().body(Map.of("jobId", jobId));
    }

    @GetMapping("/manage/llm-test-jobs/{jobId}")
    @Operation(
        summary = "Poll a background LLM test job",
        description = "Returns status RUNNING, DONE (with result), FAILED (with error) or CANCELLED. 404 if the job is unknown or expired.",
        responses = {
            @ApiResponse(responseCode = "200", description = "Job state"),
            @ApiResponse(responseCode = "404", description = "Unknown or expired job")
        }
    )
    public ResponseEntity<?> getLlmTestJob(@PathVariable String jobId) {
        return llmTestJobService.snapshot(jobId)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.status(404)
                        .body(ErrorResponse.of("Job not found or expired (jobs are lost on backend restart)")));
    }

    @DeleteMapping("/manage/llm-test-jobs/{jobId}")
    @Operation(
        summary = "Cancel a background LLM test job",
        responses = {
            @ApiResponse(responseCode = "204", description = "Job cancelled (or already finished)"),
            @ApiResponse(responseCode = "404", description = "Unknown or expired job")
        }
    )
    public ResponseEntity<?> cancelLlmTestJob(@PathVariable String jobId) {
        return llmTestJobService.cancel(jobId)
                ? ResponseEntity.noContent().build()
                : ResponseEntity.status(404).body(ErrorResponse.of("Job not found or expired"));
    }

    // ── JS script test endpoint ───────────────────────────────────────────────

    /**
     * Test a JUDGING judgment JS script against user-provided plain-string model outputs.
     * The script receives {@code origModelOutput} and {@code verifierModelOutput} string variables.
     * Used by the UI editor to allow users to test their judgment scripts before saving.
     */
    @PostMapping("/manage/js/test-judgment")
    @Operation(
        summary = "Test a JUDGING judgment JS script",
        description = """
            Evaluates a judgment JS script against provided plain-string model outputs.
            The script receives `origModelOutput` and `verifierModelOutput` string variables.
            Must return an object with `similarity_percentage`, `judgment`, `summary`, and optionally `findings`.
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Script evaluated successfully"),
            @ApiResponse(responseCode = "400", description = "Script evaluation error")
        }
    )
    public ResponseEntity<?> testJudgmentJsScript(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> request) {
        String script = request.getOrDefault(MessageConstants.SCRIPT, "");
        String origModelOutput = request.getOrDefault("origModelOutput", "");
        String verifierModelOutput = request.getOrDefault("verifierModelOutput", "");

        if (script.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(MessageConstants.MSG_SCRIPT_EMPTY));
        }

        Map<String, Object> result = agentFlowService.evaluateJudgmentJsScript(script, origModelOutput, verifierModelOutput);
        if (result.containsKey(MessageConstants.ERROR)) {
            return ResponseEntity.badRequest().body(result);
        }
        return ResponseEntity.ok(result);
    }

    /**
     * Test a LLM_LOG_JS script against user-provided request and response JSON payloads.
     * The script receives {@code request} and {@code response} variables.
     * Used by the UI editor to allow users to test LLM_LOG_JS scripts before saving.
     */
    @PostMapping("/manage/js/test-llm-log")
    @Operation(
        summary = "Test a LLM_LOG_JS analysis script",
        description = """
            Evaluates a LLM_LOG_JS script against provided request and response JSON payloads.
            The script receives `request` (parsed request_payload JSON) and
            `response` (parsed response_payload JSON) variables.
            Must return an object with `status`, `summary`, and `findings` fields.
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Script evaluated successfully"),
            @ApiResponse(responseCode = "400", description = "Script evaluation error")
        }
    )
    public ResponseEntity<?> testLlmLogJsScript(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> request) {
        String script = request.getOrDefault(MessageConstants.SCRIPT, "");
        String requestJson = request.getOrDefault("requestJson", "{}");
        String responseJson = request.getOrDefault("responseJson", "{}");

        if (script.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(MessageConstants.MSG_SCRIPT_EMPTY));
        }

        Map<String, Object> result = agentFlowService.evaluateLlmLogJsScript(script, requestJson, responseJson);
        if (result.containsKey(MessageConstants.ERROR)) {
            return ResponseEntity.badRequest().body(result);
        }
        return ResponseEntity.ok(result);
    }

    /**
     * Test a JavaScript script against a user-provided JSON input.
     * Evaluates the script in a sandboxed ScriptEngine and returns the result.
     * Used by the UI editor to allow users to test their JS scripts before saving.
     */
    @PostMapping("/manage/js/test")
    @Operation(
        summary = "Test a JavaScript analysis script",
        description = """
            Evaluates a JavaScript script against a provided JSON input string.
            The script receives a `context` variable containing the parsed JSON object
            and must return an object with `status`, `summary`, and `findings` fields.

            Returns the evaluation result or an error message if the script fails.
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Script evaluated successfully"),
            @ApiResponse(responseCode = "400", description = "Script evaluation error")
        }
    )
    public ResponseEntity<?> testJsScript(
            @org.springframework.web.bind.annotation.RequestBody Map<String, String> request) {
        String script = request.getOrDefault(MessageConstants.SCRIPT, "");
        String inputJson = request.getOrDefault("inputJson", "{}");

        if (script.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(MessageConstants.MSG_SCRIPT_EMPTY));
        }

        Map<String, Object> result = agentFlowService.evaluateJsScript(script, inputJson);
        if (result.containsKey(MessageConstants.ERROR)) {
            return ResponseEntity.badRequest().body(result);
        }
        return ResponseEntity.ok(result);
    }

    private AgentConfigService.ImportMode resolveImportMode(String mode) {
        try {
            return AgentConfigService.ImportMode.valueOf(mode.toUpperCase());
        } catch (IllegalArgumentException e) {
            return AgentConfigService.ImportMode.REWRITE;
        }
    }
}
