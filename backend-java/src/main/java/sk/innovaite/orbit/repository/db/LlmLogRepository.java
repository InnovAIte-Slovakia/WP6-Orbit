package sk.innovaite.orbit.repository.db;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.postgresql.util.PGobject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import sk.innovaite.orbit.controller.MessageConstants;
import sk.innovaite.orbit.entity.LlmLogEntity;
import sk.innovaite.orbit.query.OrbitLogEntryView;
import sk.innovaite.orbit.query.OrbitLogFilter;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Repository
@RequiredArgsConstructor
public class LlmLogRepository {

    private static final Logger log = LoggerFactory.getLogger(LlmLogRepository.class);
    private static final ObjectMapper objectMapper = new ObjectMapper();

    // ── SQL Injection Prevention ───────────────────────────────────────────────
    /** SQL keywords that must be blocked in user-provided SQL WHERE clauses. */
    private static final String[] SQL_BLOCKED_KEYWORDS = {";", "--", "DROP ", "DELETE ", "INSERT ", "UPDATE ", "TRUNCATE "};

    // ── Table Names ─────────────────────────────────────────────────────────────
    private static final String TABLE_LLM_LOGS = "orbit_llm_logs";
    private static final String SQL_SELECT = "SELECT ";

    // ── SQL Column Names (used in queries and result mapping) ─────────────────
    private static final String COL_REQUEST_ID = "request_id";
    private static final String COL_START_TIME = "start_time";
    private static final String COL_END_TIME = "end_time";
    private static final String COL_MODEL = "model";
    private static final String COL_REQUEST_PAYLOAD = "request_payload";
    private static final String COL_RESPONSE_PAYLOAD = "response_payload";
    private static final String COL_KEY_ALIAS = "key_alias";
    private static final String COL_TEAM_ALIAS = "team_alias";
    private static final String COL_USER_AGENT = "user_agent";
    private static final String COL_PROMPT_TOKENS = "prompt_tokens";
    private static final String COL_COMPLETION_TOKENS = "completion_tokens";
    private static final String COL_REASONING_TOKENS = "reasoning_tokens";
    private static final String COL_SPEND = "spend";
    private static final String COL_STATUS = "status";
    private static final String COL_CACHE_HIT = "cache_hit";
    private static final String COL_HAS_TOOL_CALLS = "has_tool_calls";
    private static final String COL_HAS_CONTENT = "has_content";
    private static final String COL_HAS_REASONING = "has_reasoning";
    private static final String COL_FINISH_REASON = "finish_reason";
    private static final String COL_MESSAGES_COUNT = "messages_count";
    private static final String COL_CALL_TYPE = "call_type";
    private static final String COL_MODEL_ID = "model_id";
    private static final String COL_MODEL_GROUP = "model_group";
    private static final String COL_CUSTOM_LLM_PROVIDER = "custom_llm_provider";
    private static final String COL_API_BASE = "api_base";
    private static final String COL_USER = "user";
    private static final String COL_REQUESTER_IP = "requester_ip";
    private static final String COL_SESSION_ID = "session_id";
    private static final String COL_TOTAL_TOKENS = "total_tokens";
    private static final String COL_CONTENT_TEXT = "content_text";
    private static final String COL_ETL_AT = "etl_at";
    private static final String COL_ETL_SOURCE = "etl_source";
    private static final String COL_AGENT_ID = "agent_id";
    private static final String COL_MCP_NAMESPACED_TOOL_NAME = "mcp_namespaced_tool_name";
    private static final String COL_ORGANIZATION_ID = "organization_id";
    private static final String COL_REQUEST_DURATION_MS = "request_duration_ms";

    private final JdbcTemplate orbitLogsJdbcTemplate;

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJsonb(Object value) {
        if (value == null) return null;
        try {
            String json = (value instanceof PGobject) ? ((PGobject) value).getValue() : value.toString();
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            log.warn("Failed to parse JSONB column: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Validates {@code sqlWhereClause} against {@link #SQL_BLOCKED_KEYWORDS} and, if safe,
     * returns it wrapped as {@code " AND (<clause>)"}. Returns an empty string when the
     * input is null/blank. Throws {@link IllegalArgumentException} when a blocked keyword
     * is detected so the caller can return a clear 400 error to the user.
     *
     * @param sqlWhereClause the raw user-supplied WHERE fragment
     * @param callerName     method name used in the warning log message
     * @return safe extra-WHERE string, or {@code ""} when input is blank
     * @throws IllegalArgumentException if the clause contains a forbidden keyword
     */
    private String buildExtraWhere(String sqlWhereClause, String callerName) {
        if (sqlWhereClause == null || sqlWhereClause.isBlank()) {
            return "";
        }
        String upper = sqlWhereClause.toUpperCase();
        for (String keyword : SQL_BLOCKED_KEYWORDS) {
            if (upper.contains(keyword)) {
                String trimmed = keyword.trim();
                log.warn("{}: rejected dangerous sqlWhereClause (keyword='{}'): {}", callerName, trimmed, sqlWhereClause);
                throw new IllegalArgumentException(MessageConstants.MSG_SQL_FORBIDDEN_KEYWORD + "'" + trimmed + "'");
            }
        }
        return " AND (" + sqlWhereClause + ")";
    }

    /**
     * Fetch a single LLM log row matching an optional SQL WHERE clause fragment.
     * Returns the request_payload and response_payload as serialized JSON strings.
     * Used by the UI "Execute Query" helper to populate test inputs.
     *
     * @param sqlWhereClause optional extra WHERE clause; same safety rules as {@link #findByQuery}
     * @param lookbackDays   how many days back to search (must be &gt; 0)
     * @return map with keys: requestJson, responseJson, model, requestId – or empty if no row found
     */
    public Map<String, Object> findFirstByQuery(String sqlWhereClause, int lookbackDays) {
        String extraWhere = buildExtraWhere(sqlWhereClause, "findFirstByQuery");

        String query = SQL_SELECT + COL_REQUEST_ID + ", " + COL_MODEL + ", " + COL_REQUEST_PAYLOAD + ", " + COL_RESPONSE_PAYLOAD + " " +
                "FROM " + TABLE_LLM_LOGS + " " +
                "WHERE " + COL_START_TIME + " > ?" + extraWhere + " " +
                "ORDER BY random() LIMIT 1";

        int days = lookbackDays > 0 ? lookbackDays : 7;
        Instant cutoffTime = Instant.now().minus(days, ChronoUnit.DAYS);
        // Build the fully-resolved SQL shown to the user (parameter substituted for readability)
        String resolvedSql = query.replaceFirst("\\?", "'" + cutoffTime + "'");
        log.info("findFirstByQuery: resolvedSql={}", resolvedSql);

        List<Map<String, Object>> rows = orbitLogsJdbcTemplate.queryForList(query, Timestamp.from(cutoffTime));
        if (rows.isEmpty()) {
            // Return empty map but include the executed SQL so the caller can surface it
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("executedSql", resolvedSql);
            return empty;
        }

        Map<String, Object> row = rows.get(0);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("requestId", row.get(COL_REQUEST_ID));
        result.put(COL_MODEL, row.get(COL_MODEL));
        result.put("executedSql", resolvedSql);

        try {
            Map<String, Object> requestPayload = parseJsonb(row.get(COL_REQUEST_PAYLOAD));
            result.put("requestJson", objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(requestPayload != null ? requestPayload : Map.of()));
        } catch (Exception e) {
            result.put("requestJson", "{}");
        }
        try {
            Map<String, Object> responsePayload = parseJsonb(row.get(COL_RESPONSE_PAYLOAD));
            result.put("responseJson", objectMapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(responsePayload != null ? responsePayload : Map.of()));
        } catch (Exception e) {
            result.put("responseJson", "{}");
        }
        return result;
    }

    /**
     * Fetch LLM log entries matching an optional SQL WHERE clause fragment.
     * The {@code sqlWhereClause} is appended with AND to the base predicate
     * ({@code start_time > ?}). Pass {@code null} or blank string to omit the filter.
     * Results are ordered randomly and limited to {@code count} rows.
     *
     * @param count          maximum number of rows to return
     * @param sqlWhereClause optional extra WHERE clause (e.g. {@code model = 'gemma'});
     *                       must not contain semicolons or UNION to prevent SQL injection risk
     * @param lookbackDays   how many days back to search (must be &gt; 0)
     * @return matching entities with request_payload and response_payload populated
     */
    public List<LlmLogEntity> findByQuery(int count, String sqlWhereClause, int lookbackDays) {
        String extraWhere = buildExtraWhere(sqlWhereClause, "findByQuery");

        String query = SQL_SELECT + COL_REQUEST_ID + ", " + COL_START_TIME + ", " + COL_END_TIME + ", " + COL_MODEL + ", key_alias, team_alias, user_agent, " +
                "prompt_tokens, completion_tokens, reasoning_tokens, spend, status, cache_hit, has_tool_calls, " +
                "has_content, has_reasoning, finish_reason, messages_count, call_type, model_id, model_group, " +
                "custom_llm_provider, api_base, user, requester_ip, session_id, total_tokens, content_text, " +
                "etl_at, etl_source, agent_id, mcp_namespaced_tool_name, organization_id, request_duration_ms, " +
                COL_REQUEST_PAYLOAD + ", " + COL_RESPONSE_PAYLOAD + " " +
                "FROM " + TABLE_LLM_LOGS + " " +
                "WHERE " + COL_START_TIME + " > ?" + extraWhere + " " +
                "ORDER BY random() " +
                "LIMIT " + count;

        int days = lookbackDays > 0 ? lookbackDays : 7;
        Instant cutoffTime = Instant.now().minus(days, ChronoUnit.DAYS);

        log.info("findByQuery: count={}, lookbackDays={}, cutoffTime={}, extraWhere={}", count, days, cutoffTime, extraWhere.isBlank() ? "(none)" : extraWhere);
        List<Map<String, Object>> allRows = orbitLogsJdbcTemplate.queryForList(query, Timestamp.from(cutoffTime));
        log.info("findByQuery: got {} rows from database", allRows.size());

        if (allRows.isEmpty()) {
            return new ArrayList<>();
        }

        List<LlmLogEntity> result = new ArrayList<>();
        for (Map<String, Object> row : allRows) {
            result.add(mapRowToEntity(row));
        }
        return result;
    }

    /**
     * Maps a single JDBC result-set row (from {@code orbit_llm_logs}) to an {@link LlmLogEntity}.
     *
     * @param row column-name → value map from {@link JdbcTemplate#queryForList}
     * @return populated entity; spend defaults to {@code 0.0} when the column is null
     */
    private LlmLogEntity mapRowToEntity(Map<String, Object> row) {
        LlmLogEntity entity = new LlmLogEntity();
        entity.setRequestId((String) row.get(COL_REQUEST_ID));
        entity.setStartTime(row.get(COL_START_TIME) != null ? ((Timestamp) row.get(COL_START_TIME)).toInstant() : null);
        entity.setEndTime(row.get(COL_END_TIME) != null ? ((Timestamp) row.get(COL_END_TIME)).toInstant() : null);
        entity.setModel((String) row.get(COL_MODEL));
        entity.setKeyAlias((String) row.get(COL_KEY_ALIAS));
        entity.setTeamAlias((String) row.get(COL_TEAM_ALIAS));
        entity.setUserAgent((String) row.get(COL_USER_AGENT));
        entity.setPromptTokens((Integer) row.get(COL_PROMPT_TOKENS));
        entity.setCompletionTokens((Integer) row.get(COL_COMPLETION_TOKENS));
        entity.setReasoningTokens((Integer) row.get(COL_REASONING_TOKENS));
        Number spend = (Number) row.get(COL_SPEND);
        entity.setSpend(spend != null ? spend.doubleValue() : 0.0);
        entity.setStatus((String) row.get(COL_STATUS));
        entity.setCacheHit((String) row.get(COL_CACHE_HIT));
        entity.setHasToolCalls((Boolean) row.get(COL_HAS_TOOL_CALLS));
        entity.setHasContent((Boolean) row.get(COL_HAS_CONTENT));
        entity.setHasReasoning((Boolean) row.get(COL_HAS_REASONING));
        entity.setFinishReason((String) row.get(COL_FINISH_REASON));
        entity.setMessagesCount((Integer) row.get(COL_MESSAGES_COUNT));
        entity.setCallType((String) row.get(COL_CALL_TYPE));
        entity.setModelId((String) row.get(COL_MODEL_ID));
        entity.setModelGroup((String) row.get(COL_MODEL_GROUP));
        entity.setCustomLlmProvider((String) row.get(COL_CUSTOM_LLM_PROVIDER));
        entity.setApiBase((String) row.get(COL_API_BASE));
        entity.setUser((String) row.get(COL_USER));
        entity.setRequesterIp((String) row.get(COL_REQUESTER_IP));
        entity.setSessionId((String) row.get(COL_SESSION_ID));
        entity.setTotalTokens((Integer) row.get(COL_TOTAL_TOKENS));
        entity.setContentText((String) row.get(COL_CONTENT_TEXT));
        entity.setEtlAt(row.get(COL_ETL_AT) != null ? ((Timestamp) row.get(COL_ETL_AT)).toInstant() : null);
        entity.setEtlSource((String) row.get(COL_ETL_SOURCE));
        entity.setAgentId((String) row.get(COL_AGENT_ID));
        entity.setMcpNamespacedToolName((String) row.get(COL_MCP_NAMESPACED_TOOL_NAME));
        entity.setOrganizationId((String) row.get(COL_ORGANIZATION_ID));
        entity.setRequestDurationMs((Integer) row.get(COL_REQUEST_DURATION_MS));
        entity.setRequestPayload(parseJsonb(row.get(COL_REQUEST_PAYLOAD)));
        entity.setResponsePayload(parseJsonb(row.get(COL_RESPONSE_PAYLOAD)));
        return entity;
    }

    public List<LlmLogEntity> findRandom(int count, int lookbackDays) {
        String query = SQL_SELECT + COL_REQUEST_ID + ", " + COL_START_TIME + ", " + COL_END_TIME + ", " + COL_MODEL + ", key_alias, team_alias, user_agent, " +
                "prompt_tokens, completion_tokens, reasoning_tokens, spend, status, cache_hit, has_tool_calls, " +
                "has_content, has_reasoning, finish_reason, messages_count, call_type, model_id, model_group, " +
                "custom_llm_provider, api_base, user, requester_ip, session_id, total_tokens, content_text, " +
                "etl_at, etl_source, agent_id, mcp_namespaced_tool_name, organization_id, request_duration_ms, " +
                COL_REQUEST_PAYLOAD + ", " + COL_RESPONSE_PAYLOAD + " " +
                "FROM " + TABLE_LLM_LOGS + " " +
                "WHERE " + COL_START_TIME + " > ? " +
                "ORDER BY random() " +
                "LIMIT " + count;

        int days = lookbackDays > 0 ? lookbackDays : 7;
        Instant cutoffTime = Instant.now().minus(days, ChronoUnit.DAYS);

        log.info("findRandom: query with count={}, lookbackDays={}, cutoffTime={}", count, days, cutoffTime);
        List<Map<String, Object>> allRows = orbitLogsJdbcTemplate.queryForList(query, Timestamp.from(cutoffTime));
        log.info("findRandom: got {} rows from database", allRows.size());

        if (allRows.isEmpty()) {
            return new ArrayList<>();
        }

        List<LlmLogEntity> result = new ArrayList<>();
        for (Map<String, Object> row : allRows) {
            result.add(mapRowToEntity(row));
        }
        return result;
    }

    // ── Finite query API (POST /api/query/orbit-logs) ────────────────────────────
    // Columns of the response view. Payload columns and identity/network columns are never selected.
    private static final String QUERY_METADATA_COLUMNS =
            "request_id, start_time, end_time, model, model_group, status, agent_id, key_alias, "
            + "prompt_tokens, completion_tokens, reasoning_tokens, total_tokens, spend, request_duration_ms, "
            + "finish_reason, call_type, has_tool_calls, has_content, has_reasoning, messages_count";

    /**
     * Finite, parameterised query over {@code orbit_llm_logs}. The SQL is built only from fixed
     * fragments; every value (window, filters, limit) is bound as a JDBC parameter. Does not use
     * {@link #findByQuery} / {@link #buildExtraWhere}. {@code content_text} is selected only when
     * {@code filter.includeContent()} is true; {@code request_payload}/{@code response_payload} never.
     *
     * @param filter validated filter; optional strings are {@code null} when not applied
     * @return entries ordered by start_time DESC, request_id ASC, at most {@code filter.limit()}
     */
    public List<OrbitLogEntryView> findForQuery(OrbitLogFilter filter) {
        StringBuilder sql = new StringBuilder(SQL_SELECT).append(QUERY_METADATA_COLUMNS);
        if (filter.includeContent()) {
            sql.append(", content_text");
        }
        sql.append(" FROM ").append(TABLE_LLM_LOGS)
                .append(" WHERE start_time >= ? AND start_time < ?");
        List<Object> args = new ArrayList<>();
        args.add(Timestamp.from(filter.from()));
        args.add(Timestamp.from(filter.to()));
        appendEquals(sql, args, "agent_id", filter.agentId());
        appendEquals(sql, args, "model", filter.model());
        appendEquals(sql, args, "status", filter.status());
        appendEquals(sql, args, "key_alias", filter.keyAlias());
        sql.append(" ORDER BY start_time DESC, request_id ASC LIMIT ?");
        args.add(filter.limit());

        boolean withContent = filter.includeContent();
        return orbitLogsJdbcTemplate.query(sql.toString(), (rs, rowNum) -> mapQueryRow(rs, withContent), args.toArray());
    }

    /** Appends a fixed {@code AND column = ?} fragment (column is a code constant) when the value is set. */
    private static void appendEquals(StringBuilder sql, List<Object> args, String column, String value) {
        if (value != null && !value.isBlank()) {
            sql.append(" AND ").append(column).append(" = ?");
            args.add(value);
        }
    }

    private static OrbitLogEntryView mapQueryRow(ResultSet rs, boolean withContent) throws SQLException {
        return new OrbitLogEntryView(
                rs.getString(COL_REQUEST_ID),
                toInstant(rs.getTimestamp(COL_START_TIME)),
                toInstant(rs.getTimestamp(COL_END_TIME)),
                rs.getString(COL_MODEL),
                rs.getString(COL_MODEL_GROUP),
                rs.getString(COL_STATUS),
                rs.getString(COL_AGENT_ID),
                rs.getString(COL_KEY_ALIAS),
                getInteger(rs, COL_PROMPT_TOKENS),
                getInteger(rs, COL_COMPLETION_TOKENS),
                getInteger(rs, COL_REASONING_TOKENS),
                getInteger(rs, COL_TOTAL_TOKENS),
                getDouble(rs, COL_SPEND),
                getInteger(rs, COL_REQUEST_DURATION_MS),
                rs.getString(COL_FINISH_REASON),
                rs.getString(COL_CALL_TYPE),
                getBoolean(rs, COL_HAS_TOOL_CALLS),
                getBoolean(rs, COL_HAS_CONTENT),
                getBoolean(rs, COL_HAS_REASONING),
                getInteger(rs, COL_MESSAGES_COUNT),
                withContent ? rs.getString(COL_CONTENT_TEXT) : null);
    }

    private static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }

    private static Integer getInteger(ResultSet rs, String col) throws SQLException {
        int v = rs.getInt(col);
        return rs.wasNull() ? null : v;
    }

    private static Double getDouble(ResultSet rs, String col) throws SQLException {
        double v = rs.getDouble(col);
        return rs.wasNull() ? null : v;
    }

    private static Boolean getBoolean(ResultSet rs, String col) throws SQLException {
        boolean v = rs.getBoolean(col);
        return rs.wasNull() ? null : v;
    }
}
