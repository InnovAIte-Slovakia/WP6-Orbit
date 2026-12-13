package sk.innovaite.orbit.query;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;

import java.time.Instant;

/**
 * Metadata view of one {@code orbit_llm_logs} row. Identity is {@code requestId} + {@code startTime}.
 * Never carries payloads, user, requester_ip, session_id, organization_id or api_base.
 * Null fields are omitted.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OrbitLogEntryView(
        String requestId,
        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant startTime,
        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant endTime,
        String model,
        String modelGroup,
        String status,
        String agentId,
        String keyAlias,
        Integer promptTokens,
        Integer completionTokens,
        Integer reasoningTokens,
        Integer totalTokens,
        Double spend,
        Integer requestDurationMs,
        String finishReason,
        String callType,
        Boolean hasToolCalls,
        Boolean hasContent,
        Boolean hasReasoning,
        Integer messagesCount,
        String contentText) {
}
