package sk.innovaite.orbit.controller;

/**
 * Constants for API response field names and common messages.
 * Used to eliminate magic string duplication (SonarQube rule java:S1192).
 */
public final class MessageConstants {

    private MessageConstants() {
        // Utility class - prevent instantiation
    }

    // ── API Response Field Names ─────────────────────────────────────────────

    /** Response field name for success status. */
    public static final String SUCCESS = "success";

    /** Response field name for error message. */
    public static final String MESSAGE = "message";

    /** Response field name for error details. */
    public static final String ERROR = "error";

    /** Response field name for flow count. */
    public static final String FLOW_COUNT = "flowCount";

    /** Response field name for config file path. */
    public static final String CONFIG_FILE = "configFile";

    /** Response field name for imported file name. */
    public static final String IMPORTED_FROM = "importedFrom";

    /** Response field name for import mode. */
    public static final String IMPORT_MODE = "importMode";

    /** Response field name for triggered status. */
    public static final String TRIGGERED = "triggered";

    /** Response field name for flow name. */
    public static final String FLOW_NAME = "flowName";

    /** Response field name for YAML content. */
    public static final String YAML = "yaml";

    /** Response field name for flows list. */
    public static final String FLOWS = "flows";

    /** Response field name for filename. */
    public static final String FILENAME = "filename";

    /** Request body field name for a JavaScript script payload. */
    public static final String SCRIPT = "script";

    /** Response field name for deleted item name. */
    public static final String DELETED = "deleted";

    // ── Common Messages ───────────────────────────────────────────────────────

    /** Error message prefix for invalid YAML. */
    public static final String INVALID_YAML_PREFIX = "Invalid YAML: ";

    /** Error message prefix for internal errors. */
    public static final String INTERNAL_ERROR_PREFIX = "Internal error: ";

    /** Message for empty uploaded file. */
    public static final String MSG_UPLOADED_FILE_EMPTY = "Uploaded file is empty";

    /** Message for invalid file extension. */
    public static final String MSG_ONLY_YAML_ACCEPTED = "Only .yml / .yaml files are accepted";

    /** Message for configuration applied successfully. */
    public static final String MSG_CONFIG_APPLIED = "Configuration applied and flows reloaded";

    /** Message for configuration imported successfully. */
    public static final String MSG_CONFIG_IMPORTED = "Configuration imported and flows reloaded";

    /** Message for execution triggered. */
    public static final String MSG_EXECUTION_TRIGGERED = "Execution triggered for flow '%s'";

    /** Message for missing traceId. */
    public static final String MSG_TRACE_ID_REQUIRED = "traceId is required";

    /** Message for missing spanId. */
    public static final String MSG_SPAN_ID_REQUIRED = "spanId is required";

    /** Message for missing row. */
    public static final String MSG_NO_MATCHING_ROW = "No matching row found in orbit_llm_logs";

    /** Message prefix for a forbidden keyword detected in a user-supplied SQL WHERE clause. */
    public static final String MSG_SQL_FORBIDDEN_KEYWORD = "WHERE clause contains a forbidden keyword: ";

    /** Message prefix for a PostgreSQL syntax error in a user-supplied SQL WHERE clause. */
    public static final String MSG_SQL_SYNTAX_ERROR = "Invalid SQL syntax in WHERE clause: ";

    /** Message prefix when the LiteLLM PostgreSQL data source cannot be reached (network / timeout). */
    public static final String MSG_DB_UNREACHABLE = "LiteLLM PostgreSQL data source is unreachable: ";

    /** Message for empty script. */
    public static final String MSG_SCRIPT_EMPTY = "Script is empty";

    /** Message for no matching trace/span found. */
    public static final String MSG_NO_TRACE_SPAN_FOUND = "No matching trace/span found in Tempo for the given query and time range.";

    /** Message for invalid fromIso. */
    public static final String MSG_INVALID_FROM_ISO = "Invalid fromIso: %s";

    /** Message for invalid toIso. */
    public static final String MSG_INVALID_TO_ISO = "Invalid toIso: %s";

    // ── LLM Controller Field Names ────────────────────────────────────────────

    /** Response field name for active model. */
    public static final String ACTIVE_MODEL = "activeModel";

    /** Response field name for models list. */
    public static final String MODELS = "models";

    /** Response field name for primary model. */
    public static final String PRIMARY_MODEL = "primaryModel";

    /** Response field name for auto-switched flag. */
    public static final String AUTO_SWITCHED = "autoSwitched";

    /** Response field name for LLM response. */
    public static final String RESPONSE = "response";

    /** Request field name for prompt. */
    public static final String PROMPT = "prompt";

    /** JSON key-value separator used in inline SSE JSON payloads (value: ":"). */
    public static final String JSON_KV_SEPARATOR = "\":\"";

    // ── LLM Controller Messages ────────────────────────────────────────────────

    /** Message for active model updated successfully. */
    public static final String MSG_ACTIVE_MODEL_UPDATED = "Active model updated successfully";

    /** Message for primary model updated successfully. */
    public static final String MSG_PRIMARY_MODEL_UPDATED = "Primary model updated successfully";

    /** Message for missing model field. */
    public static final String MSG_MODEL_FIELD_REQUIRED = "Field 'model' is required";

    /** Message for empty prompt. */
    public static final String MSG_PROMPT_EMPTY = "Prompt cannot be empty";

    /** Message prefix for LLM communication error. */
    public static final String MSG_LLM_COMMUNICATION_ERROR = "Error communicating with LLM: ";

    /** Message for processing request. */
    public static final String MSG_PROCESSING_REQUEST = "Processing your request with model: %s...";
}