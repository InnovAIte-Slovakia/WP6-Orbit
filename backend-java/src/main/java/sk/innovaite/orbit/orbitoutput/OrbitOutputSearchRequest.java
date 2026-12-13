package sk.innovaite.orbit.orbitoutput;

/**
 * Request body for the Orbit Output Search endpoint.
 *
 * <p>Searches Loki for logs produced by the orbit-agent itself
 * (service_name="orbit-agent") and optionally filters by flow name,
 * severity level, and status.  When {@code searchOnly} is {@code true}
 * the LLM analysis step is skipped and only the raw log lines are returned.
 */
public record OrbitOutputSearchRequest(

        /**
         * Optional free-text description / question about what to look for.
         * When provided it is used as context for the LLM analysis prompt.
         * May be blank – in that case the LLM still summarises whatever it finds.
         */
        String description,

        /**
         * Optional flow name filter (exact match, case-insensitive).
         * When null / blank all flows are searched.
         */
        String flowName,

        /**
         * Optional log level filter: warn, error, info.
         * When null / blank all levels are searched.
         */
        String level,

        /**
         * Optional status filter: anomalies_found, ok, error, no_logs.
         * When null / blank all statuses are searched.
         */
        String status,

        /**
         * Optional ISO-8601 start of the search window.
         * When null the service defaults to 48 h before {@code toIso}.
         */
        String fromIso,

        /**
         * Optional ISO-8601 end of the search window.
         * When null the service defaults to now.
         */
        String toIso,

        /**
         * Maximum number of Loki log lines to retrieve (default 500).
         */
        Integer maxLines,

        /**
         * When {@code true} the LLM analysis step is skipped.
         * Only the Loki query and raw log lines are returned.
         * Default: {@code false} (full search + analyse pipeline).
         */
        Boolean searchOnly
) {
    /** Compact constructor – apply defaults. */
    public OrbitOutputSearchRequest {
        if (maxLines == null || maxLines <= 0) maxLines = 500;
        if (searchOnly == null) searchOnly = false;
    }
}
