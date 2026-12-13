package sk.innovaite.orbit.query;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.parameters.RequestBody;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import sk.innovaite.orbit.controller.dto.ErrorResponse;

import java.util.List;

/**
 * Finite JSON query API over {@code orbit_llm_logs} for read-scoped agents. Authorization
 * ({@code view:read} PAT or viewer-or-higher JWT) is enforced by the {@code /api/query/**} matcher
 * in {@code SecurityConfig}.
 */
@RestController
@RequestMapping("/api/query")
@Tag(name = "Query", description = "Finite, read-scoped query APIs for agents")
@SecurityRequirement(name = "bearerAuth")
public class OrbitLogQueryController {

    private static final Logger log = LoggerFactory.getLogger(OrbitLogQueryController.class);

    static final String MSG_INVALID_REQUEST = "Invalid request body";
    static final String MSG_DB_UNREACHABLE = "The orbit logs database is currently unreachable";
    static final String MSG_DB_FAILURE = "The query could not be completed";

    private final OrbitLogQueryService service;

    public OrbitLogQueryController(OrbitLogQueryService service) {
        this.service = service;
    }

    @PostMapping(value = "/orbit-logs", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    @Operation(
            summary = "Query orbit LLM logs (finite)",
            description = """
                    Returns a finite JSON list of orbit_llm_logs metadata for the window [from, to), newest first
                    (start_time DESC, request_id ASC). Filters are exact, case-sensitive matches combined with AND.
                    The window must be after 'from' and at most 31 days. limit defaults to 100 (1..1000).
                    Payload columns are never returned; contentText only when includeContent=true.
                    view:read is a global read scope: there is no per-agent or per-owner filtering.
                    """)
    @RequestBody(content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
            examples = @ExampleObject(name = "Last day, one agent", value = """
                    {
                      "from": "2026-11-01T00:00:00Z",
                      "to": "2026-11-02T00:00:00Z",
                      "agentId": "agent-42",
                      "status": "success",
                      "limit": 50,
                      "includeContent": false
                    }""")))
    @ApiResponse(responseCode = "200", description = "Matching entries (possibly empty)",
            content = @Content(mediaType = MediaType.APPLICATION_JSON_VALUE,
                    array = @ArraySchema(schema = @Schema(implementation = OrbitLogEntryView.class)),
                    examples = @ExampleObject(value = """
                            [
                              {
                                "requestId": "req-123",
                                "startTime": "2026-11-01T10:15:30Z",
                                "endTime": "2026-11-01T10:15:32Z",
                                "model": "gemma-3",
                                "modelGroup": "gemma",
                                "status": "success",
                                "agentId": "agent-42",
                                "keyAlias": "orbit-key",
                                "promptTokens": 120,
                                "completionTokens": 80,
                                "reasoningTokens": 0,
                                "totalTokens": 200,
                                "spend": 0.0012,
                                "requestDurationMs": 2000,
                                "finishReason": "stop",
                                "callType": "completion",
                                "hasToolCalls": false,
                                "hasContent": true,
                                "hasReasoning": false,
                                "messagesCount": 3
                              }
                            ]""")))
    @ApiResponse(responseCode = "400", description = "Invalid or missing from/to, from >= to, window over 31 days, "
            + "limit outside 1..1000, or malformed body",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "401", description = "Missing or invalid credentials",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "403", description = "Authenticated without an ORBIT role or view:read",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    @ApiResponse(responseCode = "503", description = "The orbit_logs database cannot be reached",
            content = @Content(schema = @Schema(implementation = ErrorResponse.class)))
    public List<OrbitLogEntryView> queryOrbitLogs(@Valid @org.springframework.web.bind.annotation.RequestBody
                                                  OrbitLogQueryRequest request) {
        return service.query(request);
    }

    @ExceptionHandler(OrbitLogQueryException.class)
    public ResponseEntity<ErrorResponse> handleInvalid(OrbitLogQueryException e) {
        return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException e) {
        String detail = e.getBindingResult().getFieldErrors().stream()
                .map(fe -> "'" + fe.getField() + "' " + fe.getDefaultMessage())
                .sorted()
                .reduce((a, b) -> a + "; " + b)
                .orElse(MSG_INVALID_REQUEST);
        return ResponseEntity.badRequest().body(ErrorResponse.of(detail));
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ErrorResponse> handleUnreadable(HttpMessageNotReadableException e) {
        // Deliberately generic: the parser message may echo request content.
        return ResponseEntity.badRequest().body(ErrorResponse.of(MSG_INVALID_REQUEST));
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ErrorResponse> handleDatabase(DataAccessException e) {
        // Log only the exception type: driver messages can contain SQL, JDBC URLs or parameter values.
        if (DbFailureClassifier.isConnectivityFailure(e)) {
            log.warn("orbit-logs query: orbit_logs database unreachable ({})", e.getClass().getSimpleName());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(ErrorResponse.of(MSG_DB_UNREACHABLE));
        }
        log.error("orbit-logs query: unexpected database failure ({})", e.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(ErrorResponse.of(MSG_DB_FAILURE));
    }
}
