package sk.innovaite.orbit.query;

import java.time.Instant;

/**
 * Validated, normalised query for {@code orbit_llm_logs}. Window is {@code [from, to)}; optional
 * filters are {@code null} when not applied (blank values are normalised to {@code null}).
 */
public record OrbitLogFilter(
        Instant from,
        Instant to,
        String agentId,
        String model,
        String status,
        String keyAlias,
        int limit,
        boolean includeContent) {
}
