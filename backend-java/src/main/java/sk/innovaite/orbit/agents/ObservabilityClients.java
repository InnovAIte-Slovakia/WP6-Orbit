package sk.innovaite.orbit.agents;

import org.springframework.stereotype.Component;
import sk.innovaite.orbit.monitoring.LokiService;
import sk.innovaite.orbit.monitoring.OpenSearchService;
import sk.innovaite.orbit.monitoring.PrometheusService;
import sk.innovaite.orbit.monitoring.TempoService;

/**
 * Groups the observability backend clients used by agent flows to fetch data.
 *
 * <p>Bundling them keeps {@link AgentFlowService}'s constructor within the Checkstyle
 * parameter limit and gives a single injection point for all data sources.
 *
 * @param loki       Loki log client
 * @param prometheus Prometheus metrics client
 * @param tempo      Tempo trace client
 * @param openSearch OpenSearch client
 */
@Component
public record ObservabilityClients(
        LokiService loki,
        PrometheusService prometheus,
        TempoService tempo,
        OpenSearchService openSearch) {
}
