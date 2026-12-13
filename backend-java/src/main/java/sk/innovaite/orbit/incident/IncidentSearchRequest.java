package sk.innovaite.orbit.incident;

/**
 * Request body for the Incident Search endpoint.
 *
 * <p>The caller pastes a free-text incident description (e.g. an e-mail thread,
 * a Slack message, a JSON error blob) and optionally constrains the Loki search
 * to a specific time window.  When {@code fromIso} / {@code toIso} are omitted
 * the service defaults to the last 48 hours.
 */
public record IncidentSearchRequest(

        /**
         * Free-text incident description.  May contain error messages, stack-traces,
         * timestamps, service names, or any other context the caller has.
         * Required – must not be blank.
         */
        String description,

        /**
         * Optional ISO-8601 start of the search window (e.g. "2026-05-24T10:00:00Z").
         * When null the service defaults to 48 h before {@code toIso}.
         */
        String fromIso,

        /**
         * Optional ISO-8601 end of the search window (e.g. "2026-05-25T23:59:59Z").
         * When null the service defaults to now.
         */
        String toIso,

        /**
         * Maximum number of Loki log lines to retrieve per query (default 500).
         */
        Integer maxLines
) {
    /** Compact constructor – apply defaults. */
    public IncidentSearchRequest {
        if (maxLines == null || maxLines <= 0) maxLines = 500;
    }
}
