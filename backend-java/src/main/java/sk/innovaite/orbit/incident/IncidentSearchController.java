package sk.innovaite.orbit.incident;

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

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * REST controller for the Incident Search feature.
 *
 * <p>Exposes a single endpoint:
 * <pre>
 *   POST /api/incident-search
 *   Content-Type: application/json
 *   Accept: text/event-stream
 * </pre>
 *
 * <p>The pipeline runs asynchronously and pushes {@link IncidentEvent} objects
 * as SSE events. Each event has a {@code type} field that the frontend uses
 * to decide how to render it (status log, query chips, log table, analysis).
 */
@Slf4j
@RestController
@RequestMapping("/api/incident-search")
@RequiredArgsConstructor
@Tag(name = "Incident Search", description = "AI-powered incident investigation – searches Loki logs and analyses them with an LLM")
public class IncidentSearchController {

    private static final String SSE_EVENT_NAME = "event";
    private static final String SERIALIZATION_ERROR = "Serialization error";

    private final IncidentSearchService incidentSearchService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private final ExecutorService executor =
            Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "incident-search");
                t.setDaemon(true);
                return t;
            });

    @PostMapping(produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponse(responseCode = "401", description = "Missing, invalid or expired credentials", content = @Content)
    @ApiResponse(responseCode = "403", description = "Authenticated, but no ORBIT role or view:read scope", content = @Content)
    @Operation(
        summary = "Run incident search pipeline (SSE streaming)",
        description = """
            Runs the incident-search pipeline and streams results as Server-Sent Events.

            The pipeline:
            1. Generates Loki LogQL queries from the incident description using the LLM
            2. Executes the queries against Loki
            3. Analyses the retrieved logs with the LLM
            4. Streams each step as an SSE event

            **Request body:**
            ```json
            {
              "description": "Payment service is returning 500 errors since 14:00",
              "fromTime": "2024-01-15T14:00:00Z",
              "toTime":   "2024-01-15T15:00:00Z"
            }
            ```
            `fromTime` and `toTime` are optional ISO-8601 timestamps.

            **SSE event name:** `event`
            **Data:** JSON-serialised `IncidentEvent` with a `type` field:
            - `STATUS` – pipeline progress message
            - `QUERIES` – generated LogQL queries
            - `LOGS` – retrieved log entries
            - `ANALYSIS` – LLM analysis result
            - `ERROR` – pipeline error

            **Timeout:** 10 minutes (LLM calls on large log sets can be slow).
            """,
        requestBody = @io.swagger.v3.oas.annotations.parameters.RequestBody(
            required = true,
            content = @Content(
                mediaType = "application/json",
                schema = @Schema(implementation = IncidentSearchRequest.class),
                examples = @ExampleObject(value = """
                    {
                      "description": "Payment service is returning 500 errors since 14:00",
                      "fromTime": "2024-01-15T14:00:00Z",
                      "toTime":   "2024-01-15T15:00:00Z"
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
    public SseEmitter search(@RequestBody IncidentSearchRequest request) {
        if (request.description() == null || request.description().isBlank()) {
            SseEmitter emitter = new SseEmitter(0L);
            executor.execute(() -> {
                try {
                    emitter.send(SseEmitter.event()
                            .name(SSE_EVENT_NAME)
                            .data(toJson(IncidentEvent.error("Incident description must not be empty"))));
                    emitter.complete();
                } catch (IOException e) {
                    emitter.completeWithError(e);
                }
            });
            return emitter;
        }

        // 10-minute timeout – LLM calls can be slow for large log sets
        SseEmitter emitter = new SseEmitter(600_000L);

        executor.execute(() -> {
            try {
                log.info("Incident search started – description length: {} chars", request.description().length());

                incidentSearchService.search(request, event -> {
                    try {
                        emitter.send(SseEmitter.event()
                                .name(SSE_EVENT_NAME)
                                .data(toJson(event)));
                    } catch (IOException e) {
                        log.warn("SSE send failed during incident search: {}", e.getMessage());
                        throw new RuntimeException(e);
                    }
                });

                emitter.complete();
                log.info("Incident search completed");

            } catch (Exception e) {
                log.error("Incident search pipeline error", e);
                try {
                    emitter.send(SseEmitter.event()
                            .name(SSE_EVENT_NAME)
                            .data(toJson(IncidentEvent.error("Pipeline error: " + e.getMessage()))));
                } catch (IOException sendEx) {
                    log.warn("Could not send error event to SSE client (client may have disconnected): {}", sendEx.getMessage());
                }
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    private String toJson(Object obj) {
        try {
            return objectMapper.writeValueAsString(obj);
        } catch (Exception e) {
            return "{\"type\":\"ERROR\",\"message\":\"" + SERIALIZATION_ERROR + "\"}";
        }
    }
}
