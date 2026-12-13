package sk.innovaite.orbit.query;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import sk.innovaite.orbit.repository.db.LlmLogRepository;

import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("LlmLogRepository.findForQuery")
class LlmLogRepositoryQueryTest {

    private static final Instant FROM = Instant.parse("2026-11-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-11-02T00:00:00Z");

    @Mock
    private JdbcTemplate jdbc;

    private LlmLogRepository repository;

    @BeforeEach
    void setUp() {
        repository = new LlmLogRepository(jdbc);
    }

    private OrbitLogFilter filter(String agent, String model, String status, String key, int limit, boolean content) {
        return new OrbitLogFilter(FROM, TO, agent, model, status, key, limit, content);
    }

    private record Captured(String sql, Object[] args, RowMapper<OrbitLogEntryView> mapper) {
    }

    @SuppressWarnings("unchecked")
    private Captured run(OrbitLogFilter filter) {
        when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());
        repository.findForQuery(filter);
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<RowMapper<OrbitLogEntryView>> mapper = ArgumentCaptor.forClass(RowMapper.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sql.capture(), mapper.capture(), args.capture());
        return new Captured(sql.getValue(), args.getValue(), mapper.getValue());
    }

    @Test
    @DisplayName("no optional filters: fixed window predicate, ordering and limit bind")
    void baseQuery() {
        Captured c = run(filter(null, null, null, null, 100, false));

        assertThat(c.sql()).contains("FROM orbit_llm_logs")
                .contains("WHERE start_time >= ? AND start_time < ?")
                .endsWith("ORDER BY start_time DESC, request_id ASC LIMIT ?")
                .doesNotContain("agent_id = ?", "model = ?", "status = ?", "key_alias = ?");
        assertThat(c.args()).containsExactly(Timestamp.from(FROM), Timestamp.from(TO), 100);
    }

    @Test
    @DisplayName("never selects payload, identity or network columns; content_text only when requested")
    void selectedColumns() {
        String without = run(filter(null, null, null, null, 10, false)).sql();
        assertThat(without).doesNotContain("content_text", "request_payload", "response_payload", "api_base",
                "requester_ip", "session_id", "organization_id", "user", "SELECT *");
        assertThat(without).contains("request_id", "start_time", "agent_id", "key_alias", "messages_count");
    }

    @Test
    @DisplayName("includeContent adds content_text but still no payload columns")
    void withContent() {
        String sql = run(filter(null, null, null, null, 10, true)).sql();
        assertThat(sql).contains("content_text").doesNotContain("request_payload", "response_payload");
    }

    @Test
    @DisplayName("each optional filter adds one fixed '= ?' fragment and one bind, in order")
    void eachFilter() {
        assertFilter(filter("a1", null, null, null, 5, false), "AND agent_id = ?", "a1");
        org.mockito.Mockito.reset(jdbc);
        assertFilter(filter(null, "m1", null, null, 5, false), "AND model = ?", "m1");
        org.mockito.Mockito.reset(jdbc);
        assertFilter(filter(null, null, "s1", null, 5, false), "AND status = ?", "s1");
        org.mockito.Mockito.reset(jdbc);
        assertFilter(filter(null, null, null, "k1", 5, false), "AND key_alias = ?", "k1");
    }

    private void assertFilter(OrbitLogFilter f, String fragment, String value) {
        Captured c = run(f);
        assertThat(c.sql()).contains(fragment);
        assertThat(c.args()).containsExactly(Timestamp.from(FROM), Timestamp.from(TO), value, 5);
        assertThat(c.sql()).doesNotContain(value);
    }

    @Test
    @DisplayName("all filters combine with AND, binds follow placeholder order, limit is last")
    void allFilters() {
        Captured c = run(filter("a", "m", "s", "k", 7, false));

        assertThat(c.sql()).contains("start_time < ? AND agent_id = ? AND model = ? AND status = ? AND key_alias = ? ORDER BY");
        assertThat(c.args()).containsExactly(Timestamp.from(FROM), Timestamp.from(TO), "a", "m", "s", "k", 7);
        assertThat(c.sql().chars().filter(ch -> ch == '?').count()).isEqualTo(c.args().length);
    }

    @Test
    @DisplayName("malicious values are bind arguments, never part of the SQL text")
    void injectionIsBound() {
        String evil = "' OR '1'='1";
        String evil2 = "x'; DROP TABLE orbit_llm_logs; --";
        Captured c = run(filter(evil, evil2, "a\" OR 1=1", "%", 1000, false));

        assertThat(c.sql()).doesNotContain("OR '1'", "DROP", "1=1", "--", ";", "%", "'");
        assertThat(c.args()).contains(evil, evil2, "a\" OR 1=1", "%");
        assertThat(c.sql().chars().filter(ch -> ch == '?').count()).isEqualTo(c.args().length);
    }

    @Test
    @DisplayName("row mapper reads only selected columns; content_text is not read without includeContent")
    void mapperReadsOnlySelectedColumns() throws Exception {
        Captured withoutContent = run(filter(null, null, null, null, 1, false));
        ResultSet rs = mock(ResultSet.class, withSettings().strictness(Strictness.LENIENT));
        when(rs.getString("request_id")).thenReturn("r1");
        when(rs.getTimestamp("start_time")).thenReturn(Timestamp.from(FROM));
        when(rs.getInt("prompt_tokens")).thenReturn(5);
        when(rs.getBoolean("has_content")).thenReturn(true);

        OrbitLogEntryView view = withoutContent.mapper().mapRow(rs, 0);
        if (view == null) {
            throw new AssertionError("Expected non-null mapped row");
        }

        assertThat(view.requestId()).isEqualTo("r1");
        assertThat(view.startTime()).isEqualTo(FROM);
        assertThat(view.promptTokens()).isEqualTo(5);
        assertThat(view.contentText()).isNull();
        org.mockito.Mockito.verify(rs, org.mockito.Mockito.never()).getString("content_text");
    }
}
