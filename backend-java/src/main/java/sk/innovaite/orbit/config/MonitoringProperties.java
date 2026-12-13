package sk.innovaite.orbit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for monitoring data sources (Prometheus, Loki, Tempo).
 * Values are loaded from application.yml under the "monitoring" prefix.
 * Registered via @EnableConfigurationProperties in OrbitApplication.
 *
 * <p>Each source has its own {@code pollIntervalSeconds} so they can be tuned
 * independently at runtime via the {@code /api/monitoring/config} endpoint.
 * The top-level {@code pollIntervalSeconds} is kept as a legacy fallback default.
 */
@Data
@ConfigurationProperties(prefix = "monitoring")
public class MonitoringProperties {

    /**
     * Legacy shared poll interval (seconds). Used as fallback when a per-source
     * interval is not explicitly set. Kept for backward-compatibility.
     */
    private int pollIntervalSeconds = 15;

    /** Maximum number of entries to keep in memory per source (ring-buffer). */
    private int maxEntriesPerSource = 200;

    private PrometheusProps prometheus = new PrometheusProps();
    /** Second Prometheus instance used for infrastructure metrics (separate URL, same credentials). */
    private PrometheusProps prometheusInfra = new PrometheusProps();
    private LokiProps loki = new LokiProps();
    private TempoProps tempo = new TempoProps();
    private OpenSearchProps openSearch = new OpenSearchProps();

    @Data
    public static class PrometheusProps {
        private boolean enabled = true;
        private String baseUrl = "";
        /** Default empty – actual default is configured in application.yml under monitoring.prometheus.api-path */
        private String apiPath = "";
        private String username = "";
        private String password = "";
        private int timeoutSeconds = 10;
        /** PromQL query used for real-time monitoring. */
        private String defaultQuery = "up";
        /**
         * How often (seconds) to poll Prometheus.
         * Default 120 s – Prometheus metrics change slowly.
         */
        private int pollIntervalSeconds = 120;
    }

    @Data
    public static class LokiProps {

        private boolean enabled = true;
        private String baseUrl = "";
        /** Loki push API path. */
        private String pushPath = "";
        private String username = "";
        private String password = "";
        private int timeoutSeconds = 10;
        /**
         * LogQL query used for real-time log streaming.
         * service_name is the OTel resource attribute used by all OTel-instrumented apps.
         */
        private String defaultQuery = "{service_name=~\".+\"}";
        private int maxLines = 100;

        // ── Ashlin telemetry-standards labels ─────────────────────────────────
        /** Project name pushed as a Loki stream label (e.g. "orbit"). */
        private String project = "orbit";
        /** Deployment environment pushed as a Loki stream label (dev|staging|prod). */
        private String environment = "dev";
        /** Application version pushed as Loki structured metadata. */
        private String version = "unknown";

        /** How often (seconds) to poll the default Loki stream. Default 15 s. */
        private int pollIntervalSeconds = 15;
        /** How often (seconds) to poll the orbit-agent Loki stream. Default 15 s. */
        private int orbitAgentPollIntervalSeconds = 15;
        /** How often (seconds) to poll the per-service live-stream. Default 15 s. */
        private int liveStreamPollIntervalSeconds = 15;
    }

    @Data
    public static class TempoProps {

        private boolean enabled = true;

        /**
         * Direct Tempo HTTP API base URL (e.g. {@code https://tempo.example.com}).
         * When set, this takes priority over the Grafana proxy approach.
         * The service will call {@code GET {baseUrl}/api/search}.
         */
        private String baseUrl = "";

        /**
         * Grafana instance URL used as a datasource proxy for Tempo
         * (e.g. {@code https://grafana.example.com}).
         * Only used when {@code baseUrl} is blank.
         */
        private String grafanaUrl = "";

        /** Grafana datasource UID for Tempo (used only with the Grafana proxy mode). */
        private String datasourceUid = "Tempo";

        /** Path prefix for Grafana datasource proxy (used only with the Grafana proxy mode). */
        private String grafanaProxyPath = "";

        /** Tempo API path for tag discovery (v1). */
        private String apiPathTags = "";

        /** Tempo API path for tag discovery (v2). */
        private String apiPathV2Tags = "";

        /** Tempo API path for tag value discovery (v1). */
        private String apiPathTagValues = "";

        /** Tempo API path for tag value discovery (v2). */
        private String apiPathV2TagValues = "";

        /** Tempo API path for fetching a single span by ID (v2). */
        private String apiPathV2Spans = "";

        /** Bearer token – used for both direct Tempo auth and Grafana service-account auth. */
        private String token = "";
        private String username = "";
        private String password = "";
        private int timeoutSeconds = 10;
        private int maxTraces = 50;
        /**
         * How often (seconds) to poll Tempo.
         * Default 30 s for a near-live feel on the home screen.
         */
        private int pollIntervalSeconds = 30;
    }

    @Data
    public static class OpenSearchProps {

        private boolean enabled = true;

        private String baseUrl = "";

        private String username = "";

        private String password = "";

        private String apiKey = "";

        private int timeoutSeconds = 10;

        private String defaultIndex = "logs-*-infra";

        private String defaultQuery = "{\"match_all\":{}}";

        private int maxHits = 100;

        private int pollIntervalSeconds = 15;
    }
}
