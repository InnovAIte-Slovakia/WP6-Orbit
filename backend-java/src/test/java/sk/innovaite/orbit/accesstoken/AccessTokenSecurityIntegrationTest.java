package sk.innovaite.orbit.accesstoken;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import sk.innovaite.orbit.OrbitApplication;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Boots the real application with Keycloak "enabled" (a JWK URI that is never reachable, so no JWT
 * can validate) and exercises the real security chain with personal access tokens.
 */
@Disabled("Temporarily disabled on request")
@DisplayName("Access token security chain (end to end)")
class AccessTokenSecurityIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final List<String> MANAGER = List.of("orbitManagement");
    private static ConfigurableApplicationContext application;
    private static AccessTokenService service;
    private static int port;

    @BeforeAll
    static void start() {
        application = SpringApplication.run(OrbitApplication.class,
                "--spring.config.import=",
                "--server.port=0",
                "--management.server.port=0",
                "--agents.enabled=false",
                "--monitoring.prometheus.enabled=false",
                "--monitoring.prometheus-infra.enabled=false",
                "--monitoring.loki.enabled=false",
                "--monitoring.tempo.enabled=false",
                "--monitoring.opensearch.enabled=false",
                "--db-orbit-logs.host=127.0.0.1", "--db-orbit-logs.port=1",
                "--llm.api.url=http://127.0.0.1:1/v1/chat/completions",
                "--llm.api.models=local-test", "--llm.api.model=local-test",
                "--spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://127.0.0.1:1/jwks",
                "--management.tracing.enabled=false");
        service = application.getBean(AccessTokenService.class);
        port = Integer.parseInt(application.getEnvironment().getRequiredProperty("local.server.port"));
    }

    @AfterAll
    static void stop() {
        if (application != null) {
            application.close();
        }
    }

    private static int status(String method, String path, String bearer) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/orbit" + path))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .method(method, "GET".equals(method) || "DELETE".equals(method)
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString("{}"));
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    @Test
    @DisplayName("management endpoints: anonymous 401, invalid token 401, scopes decide the rest")
    void managementEndpoints() throws Exception {
        String read = service.create("u1", "alice", MANAGER, "reader", List.of("manage:read"), 30).token();
        String write = service.create("u1", "alice", MANAGER, "writer", List.of("manage:write"), 30).token();
        String none = service.create("u1", "alice", MANAGER, "identity", List.of(), 30).token();
        String path = "/api/monitoring/config";

        assertThat(status("GET", path, null)).isEqualTo(401);
        assertThat(status("GET", path, "orbpat_doesnotexist")).isEqualTo(401);

        assertThat(status("GET", path, read)).isNotIn(401, 403);
        assertThat(status("PUT", path, read)).isEqualTo(403);
        assertThat(status("DELETE", "/api/agents/manage/flows/x", read)).isEqualTo(403);

        assertThat(status("PUT", path, write)).isNotIn(401, 403);
        assertThat(status("GET", "/api/agents/config", write)).isNotIn(401, 403);
        assertThat(status("GET", "/api/agents/manage/flows", write)).isNotIn(401, 403);

        assertThat(status("GET", path, none)).isEqualTo(403);
    }

    @Test
    @DisplayName("a token can never manage tokens; the endpoint needs a Keycloak login")
    void tokensCannotManageTokens() throws Exception {
        String write = service.create("u2", "bob", MANAGER, "writer2", List.of("manage:write"), 30).token();

        assertThat(status("GET", "/api/access-tokens", null)).isEqualTo(401);
        assertThat(status("GET", "/api/access-tokens", write)).isEqualTo(403);
        assertThat(status("POST", "/api/access-tokens", write)).isEqualTo(403);
        assertThat(status("POST", "/api/access-tokens/abc/rotate", write)).isEqualTo(403);
        assertThat(status("DELETE", "/api/access-tokens/abc", write)).isEqualTo(403);
    }

    @Test
    @DisplayName("rotated and deleted tokens stop working immediately; public endpoints stay public")
    void lifecycle() throws Exception {
        var issued = service.create("u3", "carol", MANAGER, "rot", List.of("manage:write"), 30);
        String path = "/api/monitoring/config";
        assertThat(status("GET", path, issued.token())).isNotIn(401, 403);

        var rotated = service.rotate("u3", MANAGER, issued.record().getId(), 10);
        assertThat(status("GET", path, issued.token())).isEqualTo(401);
        assertThat(status("GET", path, rotated.token())).isNotIn(401, 403);

        service.delete("u3", issued.record().getId());
        assertThat(status("GET", path, rotated.token())).isEqualTo(401);

        assertThat(status("GET", "/api/status", null)).isEqualTo(200);
    }
}
