package sk.innovaite.orbit.query;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.beanvalidation.LocalValidatorFactoryBean;
import sk.innovaite.orbit.repository.db.LlmLogRepository;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
@DisplayName("OrbitLogQueryController")
class OrbitLogQueryControllerTest {

    private static final String URL = "/api/query/orbit-logs";
    private static final String FROM = "2026-11-01T00:00:00Z";
    private static final String TO = "2026-11-02T00:00:00Z";

    @Mock
    private LlmLogRepository repository;

    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        ObjectMapper mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        LocalValidatorFactoryBean validator = new LocalValidatorFactoryBean();
        validator.afterPropertiesSet();
        mvc = MockMvcBuilders.standaloneSetup(new OrbitLogQueryController(new OrbitLogQueryService(repository)))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .setValidator(validator)
                .build();
    }

    private static OrbitLogEntryView entry(String content) {
        return new OrbitLogEntryView("req-1", Instant.parse("2026-11-01T10:00:00Z"), null, "gemma", "gemma-grp",
                "success", "agent-1", "key-1", 10, 20, null, 30, 0.5, 1200, "stop", "completion",
                false, true, false, 2, content);
    }

    private String body(String json) {
        return json;
    }

    private org.springframework.test.web.servlet.ResultActions call(String json) throws Exception {
        return mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON).content(body(json)));
    }

    @Test
    @DisplayName("valid request returns 200 with metadata fields only, nulls omitted")
    void valid() throws Exception {
        when(repository.findForQuery(any())).thenReturn(List.of(entry(null)));

        call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\"}")
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].requestId").value("req-1"))
                .andExpect(jsonPath("$[0].startTime").value("2026-11-01T10:00:00Z"))
                .andExpect(jsonPath("$[0].endTime").doesNotExist())
                .andExpect(jsonPath("$[0].reasoningTokens").doesNotExist())
                .andExpect(jsonPath("$[0].totalTokens").value(30))
                .andExpect(jsonPath("$[0].agentId").value("agent-1"))
                .andExpect(jsonPath("$[0].hasContent").value(true))
                .andExpect(jsonPath("$[0].contentText").doesNotExist());

        ArgumentCaptor<OrbitLogFilter> captor = ArgumentCaptor.forClass(OrbitLogFilter.class);
        verify(repository).findForQuery(captor.capture());
        OrbitLogFilter f = captor.getValue();
        assertThat(f.limit()).isEqualTo(100);
        assertThat(f.includeContent()).isFalse();
        assertThat(f.from()).isEqualTo(Instant.parse(FROM));
        assertThat(f.to()).isEqualTo(Instant.parse(TO));
    }

    @Test
    @DisplayName("response never contains payload or identity/network fields")
    void noForbiddenFields() throws Exception {
        when(repository.findForQuery(any())).thenReturn(List.of(entry("hello")));

        String json = call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\",\"includeContent\":true}")
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        for (String forbidden : List.of("requestPayload", "responsePayload", "request_payload", "response_payload",
                "\"id\"", "\"user\"", "requester_ip", "requesterIp", "session_id", "sessionId",
                "organization_id", "organizationId", "api_base", "apiBase")) {
            assertThat(json).doesNotContain(forbidden);
        }
    }

    @Test
    @DisplayName("includeContent=true passes through contentText; false is forwarded to the repository")
    void includeContent() throws Exception {
        when(repository.findForQuery(any())).thenReturn(List.of(entry("preview text")));

        call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\",\"includeContent\":true}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].contentText").value("preview text"));

        ArgumentCaptor<OrbitLogFilter> captor = ArgumentCaptor.forClass(OrbitLogFilter.class);
        verify(repository).findForQuery(captor.capture());
        assertThat(captor.getValue().includeContent()).isTrue();
    }

    @Test
    @DisplayName("empty result is 200 with []")
    void empty() throws Exception {
        when(repository.findForQuery(any())).thenReturn(List.of());

        call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\"}")
                .andExpect(status().isOk())
                .andExpect(content().json("[]"));
    }

    @Test
    @DisplayName("blank filters are normalised to null; others are passed on exactly")
    void filtersNormalised() throws Exception {
        when(repository.findForQuery(any())).thenReturn(List.of());

        call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\",\"agentId\":\"' OR '1'='1\",\"model\":\"  \","
                + "\"status\":\"banana\",\"keyAlias\":null,\"limit\":1,\"sqlWhereClause\":\"1=1\"}")
                .andExpect(status().isOk());

        ArgumentCaptor<OrbitLogFilter> captor = ArgumentCaptor.forClass(OrbitLogFilter.class);
        verify(repository).findForQuery(captor.capture());
        OrbitLogFilter f = captor.getValue();
        assertThat(f.agentId()).isEqualTo("' OR '1'='1");
        assertThat(f.model()).isNull();
        assertThat(f.status()).isEqualTo("banana");
        assertThat(f.keyAlias()).isNull();
        assertThat(f.limit()).isEqualTo(1);
    }

    @Test
    @DisplayName("exactly 31 days and limits 1 and 1000 are accepted")
    void boundariesAccepted() throws Exception {
        when(repository.findForQuery(any())).thenReturn(List.of());

        call("{\"from\":\"2026-10-01T00:00:00Z\",\"to\":\"2026-11-01T00:00:00Z\",\"limit\":1000}")
                .andExpect(status().isOk());
        call("{\"from\":\"2026-10-01T00:00:00Z\",\"to\":\"2026-11-01T00:00:00Z\",\"limit\":1}")
                .andExpect(status().isOk());
    }

    @Test
    @DisplayName("31 days plus one second is 400")
    void rangeTooLong() throws Exception {
        call("{\"from\":\"2026-10-01T00:00:00Z\",\"to\":\"2026-11-01T00:00:01Z\"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").exists())
                .andExpect(jsonPath("$.message").exists());
    }

    @Test
    @DisplayName("from == to and from > to are 400")
    void invertedOrEmptyWindow() throws Exception {
        call("{\"from\":\"" + FROM + "\",\"to\":\"" + FROM + "\"}").andExpect(status().isBadRequest());
        call("{\"from\":\"" + TO + "\",\"to\":\"" + FROM + "\"}").andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("missing from or to is 400")
    void missingBounds() throws Exception {
        call("{\"to\":\"" + TO + "\"}").andExpect(status().isBadRequest());
        call("{\"from\":\"" + FROM + "\"}").andExpect(status().isBadRequest());
        call("{}").andExpect(status().isBadRequest());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1001, -5})
    @DisplayName("limit outside 1..1000 is 400")
    void limitOutOfRange(int limit) throws Exception {
        call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\",\"limit\":" + limit + "}")
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("overlong filter value is 400")
    void filterTooLong() throws Exception {
        call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\",\"agentId\":\"" + "a".repeat(256) + "\"}")
                .andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("malformed JSON, invalid timestamp and missing body are 400 with a generic message")
    void malformedBody() throws Exception {
        call("{not json").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Invalid request body"));
        call("{\"from\":\"yesterday\",\"to\":\"" + TO + "\"}").andExpect(status().isBadRequest());
        mvc.perform(post(URL).contentType(MediaType.APPLICATION_JSON)).andExpect(status().isBadRequest());
    }

    @Test
    @DisplayName("connectivity failures return 503 with a generic ErrorResponse")
    void connectivityFailure() throws Exception {
        when(repository.findForQuery(any())).thenThrow(
                new CannotGetJdbcConnectionException("jdbc:postgresql://secret-host:5432/db user=orbit password=pw"));

        call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\"}")
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").exists())
                .andExpect(jsonPath("$.message").value(OrbitLogQueryController.MSG_DB_UNREACHABLE))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("secret-host"))));

        org.mockito.Mockito.doThrow(
                new DataAccessResourceFailureException("I/O error", new java.net.SocketTimeoutException("timeout")))
                .when(repository).findForQuery(any());
        call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\"}").andExpect(status().isServiceUnavailable());
    }

    @Test
    @DisplayName("other database errors return 500 with a generic message")
    void unexpectedFailure() throws Exception {
        when(repository.findForQuery(any())).thenThrow(
                new DataRetrievalFailureException("ERROR: relation \"orbit_llm_logs\" does not exist; SELECT secret"));

        call("{\"from\":\"" + FROM + "\",\"to\":\"" + TO + "\"}")
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value(OrbitLogQueryController.MSG_DB_FAILURE))
                .andExpect(content().string(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("SELECT"))));
    }
}
