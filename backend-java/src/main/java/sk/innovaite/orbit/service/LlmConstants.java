package sk.innovaite.orbit.service;

/**
 * Constants for LLM API field names and values.
 * Used to eliminate magic string duplication (SonarQube rule java:S1192).
 */
public final class LlmConstants {

    private LlmConstants() {
        // Utility class - prevent instantiation
    }

    // ── LLM Request/Response Field Names ─────────────────────────────────────

    /** JSON field name for model. */
    public static final String FIELD_MODEL = "model";

    /** JSON field name for messages array. */
    public static final String FIELD_MESSAGES = "messages";

    /** JSON field name for message role. */
    public static final String FIELD_ROLE = "role";

    /** JSON field name for message content. */
    public static final String FIELD_CONTENT = "content";

    /** JSON field name for temperature. */
    public static final String FIELD_TEMPERATURE = "temperature";

    /** JSON field name for stream. */
    public static final String FIELD_STREAM = "stream";

    /** JSON field name for choices array. */
    public static final String FIELD_CHOICES = "choices";

    /** JSON field name for message object. */
    public static final String FIELD_MESSAGE = "message";

    // ── LLM Role Values ───────────────────────────────────────────────────────

    /** Role value for user messages. */
    public static final String ROLE_USER = "user";

    // ── LLM Status Values (for metrics) ───────────────────────────────────────

    /** Status value for successful LLM calls. */
    public static final String STATUS_SUCCESS = "success";

    /** Status value for failed LLM calls. */
    public static final String STATUS_ERROR = "error";

    /** Status value for timeout LLM calls. */
    public static final String STATUS_TIMEOUT = "timeout";

    /** Prefix used in human-readable HTTP error reason strings (e.g. "HTTP 429 Too Many Requests"). */
    public static final String HTTP_PREFIX = "HTTP ";

    // ── LLM Metrics Tags ───────────────────────────────────────────────────────

    /** Metric tag value for success status. */
    public static final String TAG_SUCCESS = "success";

    /** Metric tag value for error status. */
    public static final String TAG_ERROR = "error";
}