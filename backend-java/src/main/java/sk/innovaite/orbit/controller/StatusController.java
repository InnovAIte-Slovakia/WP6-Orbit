package sk.innovaite.orbit.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import sk.innovaite.orbit.config.AgentFlowProperties;
import sk.innovaite.orbit.service.LlmService;
import sk.innovaite.orbit.service.LlmLogDbHealthService;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import sk.innovaite.orbit.controller.dto.GenericApiResponse;
import java.util.stream.Collectors;

/**
 * REST controller for application status and health information.
 * Returns immediately without blocking on LLM availability check.
 * The LLM status is refreshed asynchronously in the background.
 */
@Slf4j
@RestController
@RequestMapping("/api/status")
@RequiredArgsConstructor
@Tag(name = "Status", description = "Application health and LLM model availability")
public class StatusController {

    private final LlmService llmService;
    private final AgentFlowProperties agentFlowProperties;
    private final LlmLogDbHealthService llmLogDbHealthService;

    /** Image tag of the currently running backend container (set via ORBIT_VERSION env var). */
    @Value("${ORBIT_VERSION:unknown}")
    private String backendImageTag;

    /** Image tag of the currently running frontend container (set via FRONTEND_IMAGE_TAG env var). */
    @Value("${FRONTEND_IMAGE_TAG:unknown}")
    private String frontendImageTag;

    /**
     * Get application status including all LLM models and their health.
     * Returns immediately; LLM availability is read from cached background checks.
     */
    @GetMapping
    @Operation(
        summary = "Get application status",
        description = """
            Returns the overall application status and the health of all configured LLM models.
            The response is immediate – LLM availability is read from a cached background health-check
            and does **not** block on a live LLM call.
            """,
        responses = {
            @ApiResponse(
                responseCode = "200",
                description = "Application is running",
                content = @Content(
                    mediaType = "application/json",
                    examples = @ExampleObject(value = """
                        {
                          "application": "ORBIT",
                          "version": "1.0.0",
                          "status": "UP",
                          "timestamp": "2024-01-15T10:30:00Z",
                          "llm": {
                            "activeModel": "Gemma4-31b",
                            "primaryModel": "Gemma4-31b",
                            "autoSwitched": false,
                            "models": [
                              { "name": "Gemma4-31b", "status": "UP" },
                              { "name": "qwen3.6-35b-a3b", "status": "PENDING" },
                              { "name": "agent_qwen3.6-27b", "status": "DOWN", "errorMessage": "Connection refused" }
                            ]
                          }
                        }
                        """)
                )
                )
        }
        )
    public ResponseEntity<GenericApiResponse> getStatus() {
        List<Map<String, Object>> models = llmService.getAllModelStatuses().stream()
                .map(ms -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("name", ms.name());
                    m.put("status", ms.status().name());
                    if (ms.errorMessage() != null) {
                        m.put("errorMessage", ms.errorMessage());
                    }
                    LlmService.ModelStats stats = llmService.getModelStats(ms.name());
                    m.put("stats", buildStatsMap(stats));
                    return m;
                })
                .collect(Collectors.toList());

        Map<String, Object> llmInfo = new LinkedHashMap<>();
        llmInfo.put("activeModel", llmService.getActiveModel());
        llmInfo.put("primaryModel", llmService.getPrimaryModel());
        llmInfo.put("autoSwitched", llmService.isAutoSwitched());
        llmInfo.put("models", models);
        llmInfo.put("aggregateStats", buildStatsMap(llmService.getAggregateStats()));

        Map<String, Object> imageInfo = new LinkedHashMap<>();
        imageInfo.put("backend", backendImageTag);
        imageInfo.put("frontend", frontendImageTag);

        Map<String, Object> agentConfigInfo = new LinkedHashMap<>();
        agentConfigInfo.put("persistenceMode", agentFlowProperties.getPersistenceMode().name().toLowerCase().replace('_', '-'));

        LlmLogDbHealthService.DbHealthStatus dbHealth = llmLogDbHealthService.getStatus();
        Map<String, Object> litellmPgInfo = new LinkedHashMap<>();
        litellmPgInfo.put("status", dbHealth.status().name());
        if (dbHealth.checkedAt() != null) {
            litellmPgInfo.put("checkedAt", dbHealth.checkedAt().toString());
        }
        if (dbHealth.errorMessage() != null) {
            litellmPgInfo.put("errorMessage", dbHealth.errorMessage());
        }
        Map<String, Object> dataSourcesInfo = new LinkedHashMap<>();
        dataSourcesInfo.put("litellmPostgres", litellmPgInfo);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("application", "ORBIT");
        response.put("version", "1.0.0");
        response.put("status", "UP");
        response.put("timestamp", Instant.now().toString());
        response.put("imageTags", imageInfo);
        response.put("llm", llmInfo);
        response.put("dataSources", dataSourcesInfo);
        response.put("agentConfig", agentConfigInfo);

        return ResponseEntity.ok(GenericApiResponse.success("Status retrieved", response));
    }

    /** Convert a {@link LlmService.ModelStats} snapshot to a plain map for JSON serialisation. */
    private Map<String, Object> buildStatsMap(LlmService.ModelStats stats) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("totalCalls",     stats.totalCalls());
        s.put("successCalls",   stats.successCalls());
        s.put("errorCalls",     stats.errorCalls());
        s.put("callsPerMinute", Math.round(stats.callsPerMinute() * 10.0) / 10.0);
        s.put("avgDurationMs",  Math.round(stats.avgDurationMs()));
        return s;
    }
}
