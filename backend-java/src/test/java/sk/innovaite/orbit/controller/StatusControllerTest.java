package sk.innovaite.orbit.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import sk.innovaite.orbit.config.AgentFlowProperties;
import sk.innovaite.orbit.controller.dto.GenericApiResponse;
import sk.innovaite.orbit.service.LlmLogDbHealthService;
import sk.innovaite.orbit.service.LlmLogDbHealthService.DbHealthStatus;
import sk.innovaite.orbit.service.LlmService;
import sk.innovaite.orbit.service.LlmService.LlmStatus;
import sk.innovaite.orbit.service.LlmService.ModelStats;
import sk.innovaite.orbit.service.LlmService.ModelStatus;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link StatusController}.
 *
 * Scope: pure unit test — no Spring context, no network.
 * LlmService is mocked via Mockito to exercise every branch of getStatus().
 */
@ExtendWith(MockitoExtension.class)
class StatusControllerTest {

    @Mock
    private LlmService llmService;

    @Mock
    private AgentFlowProperties agentFlowProperties;

    @Mock
    private LlmLogDbHealthService llmLogDbHealthService;

    @InjectMocks
    private StatusController statusController;

    // ── helpers ───────────────────────────────────────────────────────────────

    /** Convenience: cast the generic response data to a typed Map. */
    @SuppressWarnings("unchecked")
    private Map<String, Object> data(ResponseEntity<GenericApiResponse> response) {
        GenericApiResponse body = response.getBody();
        if (body == null) {
            throw new AssertionError("Expected non-null response body");
        }
        return (Map<String, Object>) body.getData();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> llm(ResponseEntity<GenericApiResponse> response) {
        return (Map<String, Object>) data(response).get("llm");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> models(ResponseEntity<GenericApiResponse> response) {
        return (List<Map<String, Object>>) llm(response).get("models");
    }

    // ── tests ─────────────────────────────────────────────────────────────────

    /** Zero-value stats stub — used for models with no calls yet. */
    private static final ModelStats EMPTY_STATS = new ModelStats(0L, 0L, 0L, 0.0, 0.0);

    /** Non-zero stats stub used to verify field mapping. */
    private static final ModelStats SAMPLE_STATS = new ModelStats(10L, 8L, 2L, 0.5, 320.0);

    @BeforeEach
    void defaultStubs() {
        when(agentFlowProperties.getPersistenceMode()).thenReturn(AgentFlowProperties.PersistenceMode.GIT);
        when(llmLogDbHealthService.getStatus()).thenReturn(DbHealthStatus.up());
        when(llmService.getActiveModel()).thenReturn("model-a");
        when(llmService.getPrimaryModel()).thenReturn("model-a");
        when(llmService.isAutoSwitched()).thenReturn(false);
        when(llmService.getAllModelStatuses()).thenReturn(List.of(
            new ModelStatus("model-a", LlmStatus.UP),
            new ModelStatus("model-b", LlmStatus.PENDING)
        ));
        // Default: return empty stats for every model and for aggregate.
        // lenient() avoids UnnecessaryStubbingException in tests that override getAllModelStatuses()
        // to return an empty list (so getModelStats is never called for any specific model).
        lenient().when(llmService.getModelStats(anyString())).thenReturn(EMPTY_STATS);
        lenient().when(llmService.getAggregateStats()).thenReturn(EMPTY_STATS);
    }

    @Test
    @DisplayName("HTTP 200 is always returned")
    void returnsHttpOk() {
        ResponseEntity<GenericApiResponse> response = statusController.getStatus();

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    @DisplayName("Response envelope has success=true and non-blank message")
    void responseEnvelopeIsSuccess() {
        ResponseEntity<GenericApiResponse> response = statusController.getStatus();

        GenericApiResponse body = response.getBody();
        assertThat(body).isNotNull();
        assertThat(body.getSuccess()).isTrue();
        assertThat(body.getMessage()).isNotBlank();
    }

    @Test
    @DisplayName("Top-level data fields are present: application, version, status, timestamp")
    void topLevelDataFieldsPresent() {
        Map<String, Object> data = data(statusController.getStatus());

        assertThat(data).containsKey("application");
        assertThat(data).containsKey("version");
        assertThat(data).containsKey("status");
        assertThat(data).containsKey("timestamp");
        assertThat(data.get("application")).isEqualTo("ORBIT");
        assertThat(data.get("status")).isEqualTo("UP");
    }

    @Test
    @DisplayName("LLM section reflects activeModel, primaryModel and autoSwitched from service")
    void llmSectionMapsServiceValues() {
        Map<String, Object> llm = llm(statusController.getStatus());

        assertThat(llm.get("activeModel")).isEqualTo("model-a");
        assertThat(llm.get("primaryModel")).isEqualTo("model-a");
        assertThat(llm.get("autoSwitched")).isEqualTo(false);
    }

    @Test
    @DisplayName("Models list contains one entry per model returned by the service")
    void modelsListMatchesService() {
        List<Map<String, Object>> models = models(statusController.getStatus());

        assertThat(models).hasSize(2);
    }

    @Test
    @DisplayName("Each model entry contains name and status fields")
    void modelEntryHasNameAndStatus() {
        List<Map<String, Object>> models = models(statusController.getStatus());

        Map<String, Object> first = models.get(0);
        assertThat(first).containsKey("name");
        assertThat(first).containsKey("status");
        assertThat(first.get("name")).isEqualTo("model-a");
        assertThat(first.get("status")).isEqualTo("UP");

        Map<String, Object> second = models.get(1);
        assertThat(second.get("name")).isEqualTo("model-b");
        assertThat(second.get("status")).isEqualTo("PENDING");
    }

    @Test
    @DisplayName("errorMessage field is absent when model has no error")
    void noErrorMessageWhenModelIsUp() {
        List<Map<String, Object>> models = models(statusController.getStatus());

        // model-a is UP with no errorMessage
        assertThat(models.get(0)).doesNotContainKey("errorMessage");
    }

    @Test
    @DisplayName("errorMessage field is present when model is DOWN with a reason")
    void errorMessagePresentForDownModel() {
        when(llmService.getAllModelStatuses()).thenReturn(List.of(
            new ModelStatus("model-a", LlmStatus.DOWN, "Connection refused")
        ));

        List<Map<String, Object>> models = models(statusController.getStatus());

        assertThat(models.get(0).get("errorMessage")).isEqualTo("Connection refused");
    }

    @Test
    @DisplayName("autoSwitched=true is propagated to the response")
    void autoSwitchedFlagPropagated() {
        when(llmService.isAutoSwitched()).thenReturn(true);
        when(llmService.getActiveModel()).thenReturn("model-b");
        when(llmService.getPrimaryModel()).thenReturn("model-a");

        Map<String, Object> llm = llm(statusController.getStatus());

        assertThat(llm.get("autoSwitched")).isEqualTo(true);
        assertThat(llm.get("activeModel")).isEqualTo("model-b");
        assertThat(llm.get("primaryModel")).isEqualTo("model-a");
    }

    @Test
    @DisplayName("Empty model list is handled without error")
    void emptyModelList() {
        when(llmService.getAllModelStatuses()).thenReturn(List.of());

        List<Map<String, Object>> models = models(statusController.getStatus());

        assertThat(models).isEmpty();
    }

    @Test
    @DisplayName("timestamp field is a non-blank ISO-8601 string")
    void timestampIsPresent() {
        Map<String, Object> data = data(statusController.getStatus());

        String timestamp = (String) data.get("timestamp");
        assertThat(timestamp).isNotBlank();
        // ISO-8601 instant: contains 'T' and ends with 'Z'
        assertThat(timestamp).contains("T").endsWith("Z");
    }

    // ── Stats field tests ─────────────────────────────────────────────────────

    @Test
    @DisplayName("Each model entry contains a 'stats' map with the expected keys")
    void modelEntryHasStatsMap() {
        List<Map<String, Object>> models = models(statusController.getStatus());

        for (Map<String, Object> model : models) {
            assertThat(model).containsKey("stats");
            @SuppressWarnings("unchecked")
            Map<String, Object> stats = (Map<String, Object>) model.get("stats");
            assertThat(stats).containsKeys("totalCalls", "successCalls", "errorCalls",
                                            "callsPerMinute", "avgDurationMs");
        }
    }

    @Test
    @DisplayName("Stats values in model entry match what getModelStats() returns")
    void modelStatsValuesAreMapped() {
        when(llmService.getModelStats("model-a")).thenReturn(SAMPLE_STATS);

        List<Map<String, Object>> models = models(statusController.getStatus());

        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) models.get(0).get("stats");
        assertThat(stats.get("totalCalls")).isEqualTo(10L);
        assertThat(stats.get("successCalls")).isEqualTo(8L);
        assertThat(stats.get("errorCalls")).isEqualTo(2L);
        assertThat((double) stats.get("callsPerMinute")).isEqualTo(0.5);
        assertThat((long) stats.get("avgDurationMs")).isEqualTo(320L);
    }

    @Test
    @DisplayName("LLM section contains an 'aggregateStats' map with the expected keys")
    void llmSectionHasAggregateStats() {
        Map<String, Object> llm = llm(statusController.getStatus());

        assertThat(llm).containsKey("aggregateStats");
        @SuppressWarnings("unchecked")
        Map<String, Object> agg = (Map<String, Object>) llm.get("aggregateStats");
        assertThat(agg).containsKeys("totalCalls", "successCalls", "errorCalls",
                                      "callsPerMinute", "avgDurationMs");
    }

    @Test
    @DisplayName("Aggregate stats values match what getAggregateStats() returns")
    void aggregateStatsValuesAreMapped() {
        when(llmService.getAggregateStats()).thenReturn(SAMPLE_STATS);

        @SuppressWarnings("unchecked")
        Map<String, Object> agg = (Map<String, Object>) llm(statusController.getStatus()).get("aggregateStats");
        assertThat(agg.get("totalCalls")).isEqualTo(10L);
        assertThat(agg.get("successCalls")).isEqualTo(8L);
        assertThat(agg.get("errorCalls")).isEqualTo(2L);
        assertThat((double) agg.get("callsPerMinute")).isEqualTo(0.5);
        assertThat((long) agg.get("avgDurationMs")).isEqualTo(320L);
    }

    @Test
    @DisplayName("Stats map has zero values when service reports no calls")
    void statsAreZeroWhenNoCallsMade() {
        // EMPTY_STATS is already the default stub in @BeforeEach
        List<Map<String, Object>> models = models(statusController.getStatus());

        @SuppressWarnings("unchecked")
        Map<String, Object> stats = (Map<String, Object>) models.get(0).get("stats");
        assertThat(stats.get("totalCalls")).isEqualTo(0L);
        assertThat(stats.get("successCalls")).isEqualTo(0L);
        assertThat(stats.get("errorCalls")).isEqualTo(0L);
    }
}
