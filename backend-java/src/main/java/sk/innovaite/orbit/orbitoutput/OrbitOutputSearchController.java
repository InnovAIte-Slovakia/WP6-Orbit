package sk.innovaite.orbit.orbitoutput;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import sk.innovaite.orbit.incident.IncidentEvent;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * REST controller for the Orbit Output Search feature.
 *
 * <p>Exposes two SSE endpoints:
 * <pre>
 *   POST /api/orbit-output-search          – search (+ optional LLM analysis)
 *   POST /api/orbit-output-search/analyze  – LLM analysis on pre-fetched log lines
 * </pre>
 *
 * <p>The pipeline runs asynchronously and pushes {@link IncidentEvent} objects
 * as SSE events (reusing the same event model as the Incident Search feature).
 */
@Slf4j
@RestController
@RequestMapping("/api/orbit-output-search")
@RequiredArgsConstructor
@Tag(name = "Orbit Output Search", description = "Search and analyse agent execution outputs stored in Loki")
public class OrbitOutputSearchController {

    private static final String SSE_EVENT_NAME = "event";
    private static final String SERIALIZATION_ERROR = "Serialization error";

    private final OrbitOutputSearchService orbitOutputSearchService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final ExecutorService executor =
            Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "orbit-output-search");
                t.setDaemon(true);
                return t;
            });

    // ── Search endpoint ───────────────────────────────────────────────────────

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponse(responseCode = "401", description = "Missing, invalid or expired credentials", content = @Content)
    @ApiResponse(responseCode = "403", description = "Authenticated, but no ORBIT role or view:read scope", content = @Content)
    @Operation(
        summary = "Run orbit output search pipeline (SSE streaming)",
        description = """
            Runs the orbit-output search pipeline and streams results as Server-Sent Events.

            The pipeline searches Loki for agent execution outputs matching the given filters.
            When `searchOnly` is `false` (default) the LLM also analyses the results.
            When `searchOnly` is `true` only the raw log lines are returned – use the
            `/analyze` endpoint afterwards to trigger the LLM step.

            **Request body fields (all optional):**
            - `flowName`   – filter by agent flow name
            - `level`      – filter by log level (e.g. `warn`, `error`, `info`)
            - `status`     – filter by execution status (e.g. `anomalies_found`, `ok`)
            - `maxLines`   – maximum number of log lines to retrieve (default 500)
            - `fromIso` / `toIso` – ISO-8601 time window
            - `searchOnly` – when `true` skip the LLM analysis step (default `false`)

            **SSE event name:** `event`
            **Data:** JSON-serialised `IncidentEvent` with a `type` field:
            - `STATUS`    – pipeline progress message
            - `QUERIES`   – generated LogQL queries
            - `LOG_LINES` – retrieved log entries
            - `ANALYSIS`  – LLM analysis result (only when `searchOnly=false`)
            - `ERROR`     – pipeline error

            **Timeout:** 10 minutes.
            """,
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(
                mediaType = "application/json",
                schema = @Schema(implementation = OrbitOutputSearchRequest.class),
                examples = @ExampleObject(value = """
                    {
                      "flowName": "prometheus-check",
                      "level": "warn",
                      "status": "anomalies_found",
                      "maxLines": 200,
                      "fromIso": "2024-01-15T12:00:00Z",
                      "toIso":   "2024-01-15T13:00:00Z",
                      "searchOnly": true
                    }
                    """)
            )
        ),
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream of IncidentEvent objects (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter search(@RequestBody OrbitOutputSearchRequest request) {
        // 10-minute timeout – LLM calls can be slow for large log sets
        SseEmitter emitter = new SseEmitter(600_000L);

        executor.execute(() -> {
            try {
                log.info("Orbit output search started – flowName={}, level={}, status={}, maxLines={}, searchOnly={}",
                        request.flowName(), request.level(), request.status(), request.maxLines(), request.searchOnly());

                orbitOutputSearchService.search(request, event -> {
                    try {
                        emitter.send(SseEmitter.event()
                                .name(SSE_EVENT_NAME)
                                .data(toJson(event)));
                    } catch (IOException e) {
                        log.warn("SSE send failed during orbit output search: {}", e.getMessage());
                        throw new RuntimeException(e);
                    }
                });

                emitter.complete();
                log.info("Orbit output search completed");

            } catch (Exception e) {
                log.error("Orbit output search pipeline error", e);
                try {
                    emitter.send(SseEmitter.event()
                            .name(SSE_EVENT_NAME)
                            .data(toJson(IncidentEvent.error("Pipeline error: " + e.getMessage()))));
                } catch (IOException ignored) {
                    log.debug("Could not send error SSE event during search pipeline failure (stream likely closed): {}", ignored.getMessage());
                }
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    // ── Analyze endpoint ──────────────────────────────────────────────────────

    @PostMapping(value = "/analyze", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponse(responseCode = "401", description = "Missing, invalid or expired credentials", content = @Content)
    @ApiResponse(responseCode = "403", description = "Authenticated, but no ORBIT role or view:read scope", content = @Content)
    @Operation(
        summary = "Run LLM analysis on pre-fetched orbit output log lines (SSE streaming)",
        description = """
            Accepts log lines already retrieved by a previous search call and runs
            only the LLM analysis step, streaming results as Server-Sent Events.

            This allows the user to first inspect raw search results and then
            optionally trigger the (potentially slow) LLM analysis.

            **Request body fields:**
            - `logLines`     – list of plain-text log lines from the search step (required)
            - `description`  – optional user question / context for the LLM
            - `filterSummary`– human-readable summary of the filters applied during search
            - `fromIso` / `toIso` – ISO-8601 search window (informational, passed to LLM)

            **SSE event name:** `event`
            **Data:** JSON-serialised `IncidentEvent` with a `type` field:
            - `STATUS`   – pipeline progress message
            - `ANALYSIS` – LLM analysis result (markdown)
            - `ERROR`    – pipeline error

            **Timeout:** 10 minutes.
            """,
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(
                mediaType = "application/json",
                schema = @Schema(implementation = OrbitOutputAnalyzeRequest.class),
                examples = @ExampleObject(value = """
                    {
                      "description": "Why is the prometheus-check flow firing so often?",
                      "logLines": [
                        "[2024-01-15T12:01:00Z] [warn] Anomalies found in flow prometheus-check",
                        "[2024-01-15T12:05:00Z] [warn] Anomalies found in flow prometheus-check"
                      ],
                      "filterSummary": "service_name = orbit-agent, flow = prometheus-check",
                      "fromIso": "2024-01-15T12:00:00Z",
                      "toIso":   "2024-01-15T13:00:00Z"
                    }
                    """)
            )
        ),
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream of IncidentEvent objects (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter analyze(@RequestBody OrbitOutputAnalyzeRequest request) {
        SseEmitter emitter = new SseEmitter(600_000L);

        executor.execute(() -> {
            try {
                int lineCount = request.logLines() != null ? request.logLines().size() : 0;
                log.info("Orbit output analyze started – {} log lines", lineCount);

                orbitOutputSearchService.analyze(request, event -> {
                    try {
                        emitter.send(SseEmitter.event()
                                .name(SSE_EVENT_NAME)
                                .data(toJson(event)));
                    } catch (IOException e) {
                        log.warn("SSE send failed during orbit output analyze: {}", e.getMessage());
                        throw new RuntimeException(e);
                    }
                });

                emitter.complete();
                log.info("Orbit output analyze completed");

            } catch (Exception e) {
                log.error("Orbit output analyze pipeline error", e);
                try {
                    emitter.send(SseEmitter.event()
                            .name(SSE_EVENT_NAME)
                            .data(toJson(IncidentEvent.error("Analyze error: " + e.getMessage()))));
                } catch (IOException ignored) {
                    log.debug("Could not send error SSE event during analyze pipeline failure (stream likely closed): {}", ignored.getMessage());
                }
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    // ── helpers ───────────────────────────────────────────────────────────────

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{\"type\":\"ERROR\",\"message\":\"" + SERIALIZATION_ERROR + "\"}";
        }
    }
}
