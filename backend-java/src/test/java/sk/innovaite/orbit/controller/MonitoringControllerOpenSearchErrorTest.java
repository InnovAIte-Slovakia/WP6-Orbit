package sk.innovaite.orbit.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import sk.innovaite.orbit.config.MonitoringProperties;
import sk.innovaite.orbit.monitoring.LokiService;
import sk.innovaite.orbit.monitoring.OpenSearchException;
import sk.innovaite.orbit.monitoring.OpenSearchService;
import sk.innovaite.orbit.monitoring.PrometheusService;
import sk.innovaite.orbit.monitoring.TempoService;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** OpenSearch failures must reach the UI as JSON {error, message} with a meaningful status. */
class MonitoringControllerOpenSearchErrorTest {

    private OpenSearchService openSearchService;
    private MonitoringController controller;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        openSearchService = mock(OpenSearchService.class);
        controller = new MonitoringController(
                mock(PrometheusService.class), mock(LokiService.class), mock(TempoService.class),
                openSearchService, new MonitoringProperties(), new ObjectMapper());
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
    }

    @AfterEach
    void tearDown() {
        for (String name : List.of("emitterExecutor", "scheduler")) {
            Object o = ReflectionTestUtils.getField(controller, name);
            if (o instanceof java.util.concurrent.ExecutorService es) {
                es.shutdownNow();
            }
        }
    }

    @Test
    void indicesFailureIsReportedAsBadGatewayWithMessage() throws Exception {
        when(openSearchService.fetchIndexNames()).thenThrow(new OpenSearchException(
                HttpStatus.BAD_GATEWAY, 401, "OpenSearch rejected the configured credentials (HTTP 401)", null));

        mvc.perform(get("/api/monitoring/opensearch/indices"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("error"))
                .andExpect(jsonPath("$.message").value("OpenSearch rejected the configured credentials (HTTP 401)"));
    }

    @Test
    void disabledIsReportedAsServiceUnavailable() throws Exception {
        when(openSearchService.fetchFieldNames(anyString())).thenThrow(
                new OpenSearchException(HttpStatus.SERVICE_UNAVAILABLE, "OpenSearch is disabled or not configured"));

        mvc.perform(get("/api/monitoring/opensearch/fields").param("index", "logs-*"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.message").value("OpenSearch is disabled or not configured"));
    }

    @Test
    void fieldValuesFailureKeepsOpenSearchReason() throws Exception {
        when(openSearchService.fetchFieldValues(anyString(), any())).thenThrow(new OpenSearchException(
                HttpStatus.BAD_REQUEST, 400, "OpenSearch returned HTTP 400 for values of 'message': Text fields are not optimised", null));

        mvc.perform(get("/api/monitoring/opensearch/fields/message/values").param("index", "logs-*"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(
                        "OpenSearch returned HTTP 400 for values of 'message': Text fields are not optimised"));
    }

    @Test
    void invalidFieldNameIsStillRejectedBeforeCallingOpenSearch() throws Exception {
        mvc.perform(get("/api/monitoring/opensearch/fields/{f}/values", "a b"))
                .andExpect(status().isBadRequest());
        org.mockito.Mockito.verifyNoInteractions(openSearchService);
    }
}
