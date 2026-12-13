package sk.innovaite.orbit.controller;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.ExampleObject;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import sk.innovaite.orbit.controller.dto.ErrorResponse;
import sk.innovaite.orbit.controller.dto.GenericApiResponse;
import sk.innovaite.orbit.controller.dto.LlmChatResponse;
import sk.innovaite.orbit.controller.dto.ModelListResponse;
import sk.innovaite.orbit.service.LlmConstants;
import sk.innovaite.orbit.service.LlmService;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * REST controller for LLM communication using Server-Sent Events (SSE).
 * Handles incoming prompts from the frontend and streams responses back.
 * Also exposes endpoints to query and switch the active model.
 */
@Slf4j
@RestController
@RequestMapping("/api/llm")
@RequiredArgsConstructor
@Tag(name = "LLM", description = "Interact with Large Language Models – send prompts and manage active models")
public class LlmController {

    private static final String SSE_EVENT_STATUS = "status";
    private static final String SSE_EVENT_RESPONSE = "response";

    private final LlmService llmService;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    // ── Model management ──────────────────────────────────────────────────────

    @GetMapping("/models")
    @Operation(
        summary = "List all configured models",
        description = "Returns the list of all configured LLM models and the currently active one.",
        responses = @ApiResponse(
            responseCode = "200",
            description = "Model list and active model",
            content = @Content(mediaType = "application/json", examples = @ExampleObject(value = """
                {
                  "activeModel": "Gemma4-31b",
                  "models": ["Gemma4-31b", "qwen3.6-35b-a3b", "agent_qwen3.6-27b"]
                }
                """))
        )
    )
    public ResponseEntity<ModelListResponse> getModels() {
        List<String> models = llmService.getAllModels();
        String active = llmService.getActiveModel();
        return ResponseEntity.ok(ModelListResponse.of(active, models));
    }

    @PostMapping("/active-model")
    @Operation(
        summary = "Switch the active model",
        description = "Switches the active LLM model used for all subsequent requests. Body: `{ \"model\": \"Gemma4-31b\" }`",
        responses = {
            @ApiResponse(responseCode = "200", description = "Model switched successfully",
                content = @Content(mediaType = "application/json", examples = @ExampleObject(value = """
                    {
                      "activeModel": "Gemma4-31b",
                      "primaryModel": "Gemma4-31b",
                      "autoSwitched": false,
                      "message": "Active model updated successfully"
                    }
                    """))),
            @ApiResponse(responseCode = "400", description = "Unknown model name")
        }
    )
    public ResponseEntity<?> setActiveModel(@RequestBody Map<String, String> body) {
        String model = body.get("model");
        if (model == null || model.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(MessageConstants.MSG_MODEL_FIELD_REQUIRED));
        }
        try {
            llmService.setActiveModel(model);
            log.info("Active model switched to: {}", model);
            return ResponseEntity.ok(GenericApiResponse.success(
                MessageConstants.MSG_ACTIVE_MODEL_UPDATED,
                java.util.Map.of(
                    MessageConstants.ACTIVE_MODEL, llmService.getActiveModel(),
                    MessageConstants.PRIMARY_MODEL, llmService.getPrimaryModel(),
                    MessageConstants.AUTO_SWITCHED, llmService.isAutoSwitched()
                )
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        }
    }

    @PostMapping("/primary-model")
    @Operation(
        summary = "Set the primary (preferred) model",
        description = """
            Sets the primary model for adaptive failover.
            - If the new primary is **UP**, it also becomes the active model immediately.
            - If it is **DOWN**, it is recorded as primary and the system will switch to it automatically when it recovers.

            Body: `{ "model": "Gemma4-31b" }`
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "Primary model updated"),
            @ApiResponse(responseCode = "400", description = "Unknown model name")
        }
    )
    public ResponseEntity<?> setPrimaryModel(@RequestBody Map<String, String> body) {
        String model = body.get("model");
        if (model == null || model.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(MessageConstants.MSG_MODEL_FIELD_REQUIRED));
        }
        try {
            llmService.setPrimaryModel(model);
            log.info("Primary model set to: {}", model);
            return ResponseEntity.ok(GenericApiResponse.success(
                MessageConstants.MSG_PRIMARY_MODEL_UPDATED,
                java.util.Map.of(
                    MessageConstants.ACTIVE_MODEL, llmService.getActiveModel(),
                    MessageConstants.PRIMARY_MODEL, llmService.getPrimaryModel(),
                    MessageConstants.AUTO_SWITCHED, llmService.isAutoSwitched()
                )
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(e.getMessage()));
        }
    }

    // ── Prompt endpoints ──────────────────────────────────────────────────────

    @PostMapping(value = "/prompt", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponse(responseCode = "401", description = "Missing, invalid or expired credentials", content = @Content)
    @ApiResponse(responseCode = "403", description = "Authenticated, but no ORBIT role or view:read scope", content = @Content)
    @Operation(
        summary = "Send a prompt (SSE streaming)",
        description = """
            Sends a prompt to the LLM and streams the response via Server-Sent Events.

            **Request body fields:**
            - `prompt` *(required)* – the text prompt
            - `model` *(optional)* – overrides the active model for this request only

            **SSE event names:**
            - `status` – processing status updates
            - `response` – the final LLM response
            - `error` – error message if the call fails
            """,
        responses = @ApiResponse(
            responseCode = "200",
            description = "SSE stream (text/event-stream)",
            content = @Content(mediaType = MediaType.TEXT_EVENT_STREAM_VALUE)
        )
    )
    public SseEmitter sendPrompt(@RequestBody Map<String, String> request) {
        String prompt = request.get(MessageConstants.PROMPT);
        String modelOverride = request.get(LlmConstants.FIELD_MODEL); // optional per-request override
        if (prompt == null || prompt.isBlank()) {
            SseEmitter emitter = new SseEmitter(300_000L);
            executor.execute(() -> {
                try {
                    emitter.send(SseEmitter.event()
                        .name(MessageConstants.ERROR)
                        .data("{\"" + MessageConstants.MESSAGE + MessageConstants.JSON_KV_SEPARATOR + MessageConstants.MSG_PROMPT_EMPTY + "\"}"));
                    emitter.complete();
                } catch (IOException e) {
                    emitter.completeWithError(e);
                }
            });
            return emitter;
        }

        // Resolve which model to use
        final String model;
        if (modelOverride != null && !modelOverride.isBlank()) {
            model = modelOverride;
        } else {
            model = llmService.getActiveModel();
        }

        log.info("Received LLM prompt via SSE (model: {})", model);

        // Emitter must outlive the LLM call, which may use a per-model timeout (incl. timeout retries)
        final SseEmitter emitter = new SseEmitter(llmService.getSseTimeoutMs(model));

        executor.execute(() -> {
            try {
                // Send status: processing
                sendSafe(emitter, SseEmitter.event()
                    .name(SSE_EVENT_STATUS)
                    .data("{\"" + MessageConstants.MESSAGE + MessageConstants.JSON_KV_SEPARATOR + String.format(MessageConstants.MSG_PROCESSING_REQUEST, escapeJson(model)) + "\"}"));

                String response = llmService.sendPromptWithModel(prompt, model, status -> sendSafe(emitter, SseEmitter.event()
                        .name(SSE_EVENT_STATUS)
                        .data("{\"" + MessageConstants.MESSAGE + MessageConstants.JSON_KV_SEPARATOR + escapeJson(status) + "\"}")));

                // Send the final response
                sendSafe(emitter, SseEmitter.event()
                    .name(SSE_EVENT_RESPONSE)
                    .data("{\"" + MessageConstants.MESSAGE + MessageConstants.JSON_KV_SEPARATOR + escapeJson(response) + "\"}"));

                completeEmitterSafely(emitter);
                log.info("LLM SSE response completed (model: {})", model);

            } catch (Exception e) {
                log.error("Error processing LLM prompt via SSE", e);
                sendSafe(emitter, SseEmitter.event()
                    .name(MessageConstants.ERROR)
                    .data("{\"" + MessageConstants.MESSAGE + MessageConstants.JSON_KV_SEPARATOR + MessageConstants.MSG_LLM_COMMUNICATION_ERROR + escapeJson(e.getMessage()) + "\"}"));
                completeEmitterSafely(emitter);
            }
        });

        return emitter;
    }

    @PostMapping("/prompt/sync")
    @SecurityRequirement(name = "bearerAuth")
    @ApiResponse(responseCode = "401", description = "Missing, invalid or expired credentials", content = @Content)
    @ApiResponse(responseCode = "403", description = "Authenticated, but no ORBIT role or view:read scope", content = @Content)
    @Operation(
        summary = "Send a prompt (synchronous)",
        description = """
            Simple synchronous (non-streaming) LLM call. Blocks until the LLM responds.

            **Request body fields:**
            - `prompt` *(required)* – the text prompt
            - `model` *(optional)* – overrides the active model for this request only
            """,
        responses = {
            @ApiResponse(responseCode = "200", description = "LLM response",
                content = @Content(mediaType = "application/json", examples = @ExampleObject(value = """
                    { "response": "The answer is 42.", "model": "Gemma4-31b" }
                    """))),
            @ApiResponse(responseCode = "400", description = "Empty prompt"),
            @ApiResponse(responseCode = "500", description = "LLM communication error")
        }
    )
    public ResponseEntity<?> sendPromptSync(@RequestBody Map<String, String> request) {
        String prompt = request.get(MessageConstants.PROMPT);
        String modelOverride = request.get(LlmConstants.FIELD_MODEL);

        if (prompt == null || prompt.isBlank()) {
            return ResponseEntity.badRequest().body(ErrorResponse.of(MessageConstants.MSG_PROMPT_EMPTY));
        }

        String model = (modelOverride != null && !modelOverride.isBlank())
                ? modelOverride
                : llmService.getActiveModel();

        try {
            String response = llmService.sendPromptWithModel(prompt, model, null);
            return ResponseEntity.ok(LlmChatResponse.of(response, model));
        } catch (Exception e) {
            log.error("Error processing LLM prompt", e);
            return ResponseEntity.internalServerError()
                .body(ErrorResponse.of(MessageConstants.MSG_LLM_COMMUNICATION_ERROR + e.getMessage()));
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Send an SSE event safely, ignoring IllegalStateException (emitter already completed)
     * and logging but not re-throwing IOException.
     */
    private void sendSafe(SseEmitter emitter, SseEmitter.SseEventBuilder event) {
        try {
            emitter.send(event);
        } catch (IllegalStateException e) {
            // Emitter already completed (e.g. client disconnected or timeout) – ignore
            log.debug("SSE emitter already completed, skipping send: {}", e.getMessage());
        } catch (IOException e) {
            log.warn("Failed to send SSE event", e);
        }
    }

    /**
     * Completes the SSE emitter safely.
     * An {@link IllegalStateException} is silently ignored because it indicates
     * the emitter was already completed (e.g. client disconnected or timeout),
     * which is harmless in this context.
     */
    private void completeEmitterSafely(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (IllegalStateException e) {
            // Emitter already completed – ignore
            log.debug("SSE emitter already completed, skipping complete(): {}", e.getMessage());
        }
    }

    private String escapeJson(String text) {
        if (text == null) return "";
        return text
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\n", "\\n")
            .replace("\r", "\\r")
            .replace("\t", "\\t");
    }
}
