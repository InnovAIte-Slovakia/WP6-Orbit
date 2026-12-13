package sk.innovaite.orbit.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import com.fasterxml.jackson.databind.ObjectMapper;
import sk.innovaite.orbit.config.MonitoringProperties;
import sk.innovaite.orbit.monitoring.LokiService;
import sk.innovaite.orbit.monitoring.OpenSearchService;
import sk.innovaite.orbit.monitoring.PrometheusService;
import sk.innovaite.orbit.monitoring.TempoService;

import java.time.Instant;
import java.util.ArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Endpoint-level checks that invalid label key/value are rejected with 400 before any Loki call. */
class MonitoringControllerLogQlTest {

    private LokiService lokiService;
    private MonitoringController controller;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        lokiService = mock(LokiService.class);
        MonitoringProperties props = new MonitoringProperties();
        controller = new MonitoringController(
                mock(PrometheusService.class), lokiService, mock(TempoService.class),
                mock(OpenSearchService.class), props, new ObjectMapper());
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @AfterEach
    void tearDown() {
        Object emitterExecutor = ReflectionTestUtils.getField(controller, "emitterExecutor");
        if (emitterExecutor instanceof java.util.concurrent.ExecutorService es) {
            es.shutdownNow();
        }
        Object scheduler = ReflectionTestUtils.getField(controller, "scheduler");
        if (scheduler instanceof java.util.concurrent.ExecutorService es) {
            es.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/monitoring/loki/logs-for-app", "/api/monitoring/loki/live-stream"})
    void emptyOrMalformedKeyReturns400(String path) throws Exception {
        for (String key : new String[] {"", "a.b", "a-b", "a b", "á", "app\"} |= \"x"}) {
            mvc.perform(get(path).param("labelKey", key).param("labelValue", "v"))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(lokiService);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/monitoring/loki/logs-for-app", "/api/monitoring/loki/live-stream"})
    void controlCharactersInValueReturn400(String path) throws Exception {
        for (String value : new String[] {"a\nb", "a\rb", "a\u0000b", "a\u001fb"}) {
            mvc.perform(get(path).param("labelKey", "app").param("labelValue", value))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(lokiService);
    }

    @Test
    void logsForAppEscapesInjectionPayload() throws Exception {
        when(lokiService.fetchRange(anyString(), any(Instant.class), any(Instant.class), anyInt()))
                .thenReturn(new ArrayList<>());

        mvc.perform(get("/api/monitoring/loki/logs-for-app")
                        .param("labelKey", "app").param("labelValue", "foo\"} |= \"secret"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.query").value("{app=\"foo\\\"} |= \\\"secret\"}"));

        ArgumentCaptor<String> q = ArgumentCaptor.forClass(String.class);
        verify(lokiService).fetchRange(q.capture(), any(Instant.class), any(Instant.class), anyInt());
        assertThat(q.getValue()).isEqualTo("{app=\"foo\\\"} |= \\\"secret\"}");
    }

    @Test
    void logsForAppWellFormedPairUnchanged() throws Exception {
        when(lokiService.fetchRange(anyString(), any(Instant.class), any(Instant.class), anyInt()))
                .thenReturn(new ArrayList<>());

        mvc.perform(get("/api/monitoring/loki/logs-for-app")
                        .param("labelKey", "service_name").param("labelValue", "prometheus"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.query").value("{service_name=\"prometheus\"}"));
    }
}
