package sk.innovaite.orbit.query;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;

/**
 * Request of {@code POST /api/query/orbit-logs}. Deliberately has no raw SQL / predicate field;
 * unknown JSON properties are ignored and never influence the query.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record OrbitLogQueryRequest(
        @Schema(description = "Start of the window, inclusive (ISO-8601, UTC)", example = "2026-11-01T00:00:00Z",
                requiredMode = Schema.RequiredMode.REQUIRED)
        @NotNull Instant from,
        @Schema(description = "End of the window, exclusive (ISO-8601, UTC); after 'from', at most 31 days later",
                example = "2026-11-02T00:00:00Z", requiredMode = Schema.RequiredMode.REQUIRED)
        @NotNull Instant to,
        @Schema(description = "Exact match on agent_id; null/blank = no filter", example = "agent-42")
        @Size(max = 255) String agentId,
        @Schema(description = "Exact match on model; null/blank = no filter", example = "gemma-3")
        @Size(max = 255) String model,
        @Schema(description = "Exact match on status; null/blank = no filter", example = "success")
        @Size(max = 255) String status,
        @Schema(description = "Exact match on key_alias; null/blank = no filter", example = "orbit-key")
        @Size(max = 255) String keyAlias,
        @Schema(description = "Maximum number of entries (1..1000)", example = "100", defaultValue = "100")
        @Min(1) @Max(1000) Integer limit,
        @Schema(description = "Return contentText (extracted content preview)", example = "false", defaultValue = "false")
        Boolean includeContent) {
}
