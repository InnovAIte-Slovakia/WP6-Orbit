package sk.innovaite.orbit.accesstoken;

import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import sk.innovaite.orbit.OrbitApplication;
import sk.innovaite.orbit.config.OrbitDatabaseMigrator;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The Orbit database is configured but unreachable: the application must start and keep serving
 * everything that does not need it, answer 503 (not 401, not 500) where it does, and recover by
 * itself when the database appears. Needs no database: the target is a closed port.
 */
@DisplayName("Access tokens with the Orbit database down (end to end)")
class AccessTokenDbDownIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static HttpServer jwks;
    private static RSAKey key;
    private static ConfigurableApplicationContext application;
    private static int port;

    @BeforeAll
    static void start() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("k").generate();
        String jwksJson = new JWKSet(key.toPublicJWK()).toString();
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/jwks", ex -> {
            byte[] b = jwksJson.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        });
        jwks.start();
        application = SpringApplication.run(OrbitApplication.class,
                "--spring.config.import=", "--server.port=0", "--management.server.port=0", "--agents.enabled=false",
                "--monitoring.prometheus.enabled=false", "--monitoring.prometheus-infra.enabled=false",
                "--monitoring.loki.enabled=false", "--monitoring.tempo.enabled=false",
                "--monitoring.opensearch.enabled=false",
                "--db-orbit-logs.host=127.0.0.1", "--db-orbit-logs.port=1",
                "--llm.api.url=http://127.0.0.1:1/v1/chat/completions", "--llm.api.models=m", "--llm.api.model=m",
                "--spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://127.0.0.1:"
                        + jwks.getAddress().getPort() + "/jwks",
                "--management.tracing.enabled=false",
                "--db.enabled=true", "--db.host=127.0.0.1", "--db.port=1", "--db.name=orbit",
                "--db.username=x", "--db.password=x", "--db.connection-timeout-ms=500",
                "--db.migrate-retry-ms=3600000");
        port = Integer.parseInt(application.getEnvironment().getRequiredProperty("local.server.port"));
    }

    @AfterAll
    static void stop() {
        if (application != null) {
            application.close();
        }
        if (jwks != null) {
            jwks.stop(0);
        }
    }

    private static String jwt() throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject("u1").claim("preferred_username", "alice")
                .claim("realm_access", Map.of("roles", List.of("orbitManagement")))
                .expirationTime(new Date(System.currentTimeMillis() + 300_000)).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    private static HttpResponse<String> call(String method, String path, String bearer, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:" + port + "/orbit" + path))
                .timeout(Duration.ofSeconds(15)).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    @DisplayName("the application starts and everything that does not need the database keeps working")
    void coreKeepsWorking() throws Exception {
        assertThat(application.getBean(OrbitDatabaseMigrator.class).isReady()).isFalse();
        assertThat(call("GET", "/api/status", null, null).statusCode()).isEqualTo(200);
        assertThat(call("GET", "/livez", null, null).statusCode()).isEqualTo(200);
        assertThat(call("GET", "/readyz", null, null).statusCode()).isEqualTo(200);
        assertThat(call("GET", "/api/agents/manage/flows", null, null).statusCode()).isEqualTo(401);
    }

    @Test
    @DisplayName("token management answers 503 with a message, options report available=false")
    void managementIs503() throws Exception {
        String jwt = jwt();

        HttpResponse<String> create = call("POST", "/api/access-tokens", jwt,
                "{\"name\":\"cijob\",\"scopes\":[],\"expiresInDays\":30}");
        assertThat(create.statusCode()).isEqualTo(503);
        assertThat(create.body()).contains("unavailable");
        assertThat(call("GET", "/api/access-tokens", jwt, null).statusCode()).isEqualTo(503);

        HttpResponse<String> options = call("GET", "/api/access-tokens/options", jwt, null);
        assertThat(options.statusCode()).isEqualTo(200);
        assertThat(options.body()).contains("\"available\":false").contains("\"persistent\":true");
    }

    @Test
    @DisplayName("a token on a management endpoint gets 503 (retry), a Keycloak user still gets in")
    void patGets503KeycloakStillWorks() throws Exception {
        HttpResponse<String> pat = call("GET", "/api/monitoring/config", "orbpat_" + "a".repeat(43), null);
        assertThat(pat.statusCode()).isEqualTo(503);
        assertThat(pat.headers().firstValue("Retry-After")).contains("30");

        assertThat(call("GET", "/api/monitoring/config", jwt(), null).statusCode()).isNotIn(401, 403, 503);
    }
}
