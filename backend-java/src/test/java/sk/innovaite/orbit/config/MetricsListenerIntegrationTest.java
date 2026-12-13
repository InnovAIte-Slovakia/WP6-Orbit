package sk.innovaite.orbit.config;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import sk.innovaite.orbit.OrbitApplication;

import static org.assertj.core.api.Assertions.assertThat;

/** Starts the actual application with real Tomcat listeners; no mocked HTTP or controllers. */
class MetricsListenerIntegrationTest {
    private static final int MAIN_PORT = Integer.parseInt(System.getenv().getOrDefault("SERVER_PORT", "38080"));
    private static final int METRICS_PORT = Integer.parseInt(System.getenv().getOrDefault("MANAGEMENT_SERVER_PORT", "9090"));
    private static final String BASE_PATH = System.getenv().getOrDefault("MANAGEMENT_ENDPOINTS_WEB_BASE_PATH", "/actuator");
    private static ConfigurableApplicationContext application;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5)).build();

    @BeforeAll
    static void startApplication() {
        application = SpringApplication.run(OrbitApplication.class,
                "--spring.config.import=",
                "--agents.enabled=false",
                "--monitoring.prometheus.enabled=false",
                "--monitoring.prometheus-infra.enabled=false",
                "--monitoring.loki.enabled=false",
                "--monitoring.tempo.enabled=false",
                "--monitoring.opensearch.enabled=false",
                "--db.host=127.0.0.1", "--db.port=1",
                "--db-orbit-logs.host=127.0.0.1", "--db-orbit-logs.port=1",
                "--llm.api.url=http://127.0.0.1:1/v1/chat/completions",
                "--llm.api.models=local-test", "--llm.api.model=local-test",
                "--spring.security.oauth2.resourceserver.jwt.jwk-set-uri="
                        + System.getenv().getOrDefault("ORBIT_TEST_JWK_URI", ""),
                "--management.tracing.enabled=false");
    }

    @AfterAll
    static void stopApplication() {
        if (application != null) {
            application.close();
        }
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path.replace("//", "/")))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofString());
        System.out.println("GET " + port + path + " -> " + response.statusCode());
        return response;
    }

    @Test
    void actuatorHealthHidesDetailsAndUnnecessaryEndpointsAreNotExposed() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(METRICS_PORT != -1);
        HttpResponse<String> health = get(METRICS_PORT, BASE_PATH + "/health");
        // Local DBs deliberately refuse connections; details must stay hidden even on failure.
        assertThat(health.statusCode()).isEqualTo(503);
        assertThat(health.body()).contains("\"status\":\"DOWN\"")
                .doesNotContain("components", "details", "jdbc", "diskSpace");
        assertThat(get(METRICS_PORT, BASE_PATH + "/info").statusCode()).isEqualTo(404);
        assertThat(get(METRICS_PORT, BASE_PATH + "/metrics").statusCode()).isEqualTo(404);
        assertThat(get(METRICS_PORT, BASE_PATH + "/env").statusCode()).isEqualTo(404);
        assertThat(get(MAIN_PORT, "/orbit/livez").body()).isEqualTo("{\"status\":\"UP\"}");
    }

    @Test
    void dedicatedMainPortProbesReflectApplicationAvailability() throws Exception {
        assertThat(get(MAIN_PORT, "/orbit/livez").statusCode()).isEqualTo(200);
        assertThat(get(MAIN_PORT, "/orbit/readyz").statusCode()).isEqualTo(200);
        org.springframework.boot.availability.AvailabilityChangeEvent.publish(application,
                org.springframework.boot.availability.ReadinessState.REFUSING_TRAFFIC);
        try {
            assertThat(get(MAIN_PORT, "/orbit/readyz").statusCode()).isEqualTo(503);
            assertThat(get(MAIN_PORT, "/orbit/livez").statusCode()).isEqualTo(200);
        } finally {
            org.springframework.boot.availability.AvailabilityChangeEvent.publish(application,
                    org.springframework.boot.availability.ReadinessState.ACCEPTING_TRAFFIC);
        }
    }

    @Test
    void jwtModePreservesProtectedApplicationRoutes() throws Exception {
        if (!System.getenv().getOrDefault("ORBIT_TEST_JWK_URI", "").isBlank()) {
            assertThat(application.getBeansOfType(
                    org.springframework.security.oauth2.jwt.JwtDecoder.class)).hasSize(1);
            assertThat(get(MAIN_PORT, "/orbit/api/agents/config").statusCode()).isEqualTo(401);
        }
    }

    @Test
    void disabledManagementKeepsMainProbesButNoActuatorMetrics() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(METRICS_PORT == -1);
        assertThat(application.getEnvironment().getProperty("local.management.port")).isNull();
        assertThat(get(MAIN_PORT, "/orbit/livez").statusCode()).isEqualTo(200);
        assertThat(get(MAIN_PORT, "/orbit/readyz").statusCode()).isEqualTo(200);
        assertThat(get(MAIN_PORT, "/orbit" + BASE_PATH + "/prometheus").statusCode()).isEqualTo(404);
        try (java.net.Socket socket = new java.net.Socket()) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> socket.connect(
                    new java.net.InetSocketAddress("127.0.0.1", 9090), 1000))
                    .isInstanceOf(java.io.IOException.class);
        }
    }

    @Test
    void prometheusUsesDedicatedDefaultManagementListener() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(METRICS_PORT != -1);
        assertThat(application.getEnvironment().getProperty("local.server.port")).isEqualTo(String.valueOf(MAIN_PORT));
        assertThat(application.getEnvironment().getProperty("local.management.port")).isEqualTo(String.valueOf(METRICS_PORT));
        HttpResponse<String> response = get(METRICS_PORT, BASE_PATH + "/prometheus");
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("# HELP", "jvm_memory_used_bytes");
        assertThat(get(MAIN_PORT, "/orbit" + BASE_PATH + "/prometheus").statusCode()).isEqualTo(404);
        assertThat(get(METRICS_PORT, "/orbit/api/status").statusCode()).isEqualTo(404);
        assertThat(get(METRICS_PORT, "/api/status").statusCode()).isEqualTo(404);
        HttpResponse<String> api = get(MAIN_PORT, "/orbit/api/status");
        assertThat(api.statusCode()).isEqualTo(200);
        assertThat(api.body()).contains("ORBIT");
    }
}
