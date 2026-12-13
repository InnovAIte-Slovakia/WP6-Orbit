package sk.innovaite.orbit.accesstoken;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import sk.innovaite.orbit.OrbitApplication;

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
 * Full API flow with real signed JWTs: a local JWKS endpoint plays Keycloak, so the real security
 * chain, controller, validation and owner scoping are exercised end to end.
 */
@DisplayName("Access token API (end to end, signed JWTs)")
class AccessTokenApiIntegrationTest {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static HttpServer jwks;
    private static RSAKey key;
    private static ConfigurableApplicationContext application;
    private static int port;
    private static String schema;

    @BeforeAll
    static void start() throws Exception {
        boolean db = PostgresTestSupport.url() != null && !PostgresTestSupport.url().isBlank();
        if (db) {
            schema = PostgresTestSupport.newSchema();
        }
        key = new RSAKeyGenerator(2048).keyID("test-key").generate();
        String jwksJson = new JWKSet(key.toPublicJWK()).toString();
        jwks = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwks.createContext("/jwks", exchange -> {
            byte[] body = jwksJson.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        jwks.start();
        application = SpringApplication.run(OrbitApplication.class,
                "--spring.config.import=", "--server.port=0", "--management.server.port=0",
                "--agents.enabled=false",
                "--monitoring.prometheus.enabled=false", "--monitoring.prometheus-infra.enabled=false",
                "--monitoring.loki.enabled=false", "--monitoring.tempo.enabled=false",
                "--monitoring.opensearch.enabled=false",
                "--db-orbit-logs.host=127.0.0.1", "--db-orbit-logs.port=1",
                "--llm.api.url=http://127.0.0.1:1/v1/chat/completions",
                "--llm.api.models=local-test", "--llm.api.model=local-test",
                "--spring.security.oauth2.resourceserver.jwt.jwk-set-uri=http://127.0.0.1:"
                        + jwks.getAddress().getPort() + "/jwks",
                "--management.tracing.enabled=false",
                "--db.enabled=" + db,
                "--db.host=" + (db ? PostgresTestSupport.host() : ""),
                "--db.port=" + (db ? PostgresTestSupport.port() : 5432),
                "--db.name=" + (db ? PostgresTestSupport.dbName() : "orbit"),
                "--db.schema=" + (db ? schema : "orbit"),
                "--db.username=" + PostgresTestSupport.user(),
                "--db.password=" + PostgresTestSupport.password());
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
        if (schema != null) {
            PostgresTestSupport.dropSchema(schema);
        }
    }

    private static String jwt(String sub, String username, String... roles) throws Exception {
        return jwt(sub, username, 300_000, roles);
    }

    private static String jwt(String sub, String username, long validForMillis, String... roles) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().subject(sub).claim("preferred_username", username)
                .claim("realm_access", Map.of("roles", List.of(roles)))
                .expirationTime(new Date(System.currentTimeMillis() + validForMillis)).build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    private record Resp(int status, String body) {
        JsonNode json() throws Exception {
            return JSON.readTree(body);
        }
    }

    private static Resp call(String method, String path, String bearer, String body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:" + port + "/orbit" + path))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Resp(r.statusCode(), r.body());
    }

    private static String createBody(String name, String scope, int days) {
        return "{\"name\":\"" + name + "\",\"scopes\":[" + (scope == null ? "" : "\"" + scope + "\"")
                + "],\"expiresInDays\":" + days + "}";
    }

    @Test
    @DisplayName("create, use, rotate and delete a token through the real API")
    void fullLifecycle() throws Exception {
        String alice = jwt("alice-id", "alice", "orbitManagement");

        Resp created = call("POST", "/api/access-tokens", alice, createBody("ci pipeline", "manage:write", 30));
        assertThat(created.status()).isEqualTo(201);
        String value = created.json().get("value").asText();
        String id = created.json().get("token").get("id").asText();
        assertThat(value).startsWith("orbpat_");
        assertThat(created.json().get("token").get("status").asText()).isEqualTo("ACTIVE");
        assertThat(created.json().get("token").toString()).doesNotContain(value);

        Resp listed = call("GET", "/api/access-tokens", alice, null);
        assertThat(listed.status()).isEqualTo(200);
        assertThat(listed.json()).hasSize(1);
        assertThat(listed.body()).doesNotContain(value).doesNotContain("tokenHash");

        assertThat(call("GET", "/api/monitoring/config", value, null).status()).isNotIn(401, 403);

        Resp rotated = call("POST", "/api/access-tokens/" + id + "/rotate", alice, null);
        assertThat(rotated.status()).isEqualTo(200);
        String newValue = rotated.json().get("value").asText();
        assertThat(newValue).isNotEqualTo(value);
        assertThat(call("GET", "/api/monitoring/config", value, null).status()).isEqualTo(401);
        assertThat(call("GET", "/api/monitoring/config", newValue, null).status()).isNotIn(401, 403);

        assertThat(call("DELETE", "/api/access-tokens/" + id, alice, null).status()).isEqualTo(204);
        assertThat(call("GET", "/api/monitoring/config", newValue, null).status()).isEqualTo(401);
        assertThat(call("GET", "/api/access-tokens", alice, null).json()).isEmpty();
    }

    @Test
    @DisplayName("users only see and change their own tokens; others get 404")
    void ownerIsolation() throws Exception {
        String bob = jwt("bob-id", "bob", "orbitManagement");
        String eve = jwt("eve-id", "eve", "orbitManagement");
        String id = call("POST", "/api/access-tokens", bob, createBody("bobs token", "manage:read", 30))
                .json().get("token").get("id").asText();

        assertThat(call("GET", "/api/access-tokens", eve, null).json()).isEmpty();
        assertThat(call("DELETE", "/api/access-tokens/" + id, eve, null).status()).isEqualTo(404);
        assertThat(call("POST", "/api/access-tokens/" + id + "/rotate", eve, null).status()).isEqualTo(404);
        assertThat(call("GET", "/api/access-tokens", bob, null).json()).hasSize(1);
    }

    @Test
    @DisplayName("users without the management role get no scopes and cannot grant them")
    void scopesCappedByRole() throws Exception {
        String plain = jwt("plain-id", "pat", "some-other-role");

        Resp options = call("GET", "/api/access-tokens/options", plain, null);
        assertThat(options.json().get("allowedScopes")).isEmpty();
        assertThat(options.json().get("maxLifetimeDays").asInt()).isEqualTo(365);

        assertThat(call("POST", "/api/access-tokens", plain, createBody("sneaky token", "manage:write", 30)).status())
                .isEqualTo(403);
        Resp identityOnly = call("POST", "/api/access-tokens", plain, createBody("identity only", null, 30));
        assertThat(identityOnly.status()).isEqualTo(201);
        assertThat(call("GET", "/api/monitoring/config", identityOnly.json().get("value").asText(), null).status())
                .isEqualTo(403);
        assertThat(call("GET", "/api/monitoring/config", plain, null).status()).isEqualTo(403);
    }

    @Test
    @DisplayName("invalid requests are rejected with a message")
    void validation() throws Exception {
        String carol = jwt("carol-id", "carol", "orbitManagement");

        assertThat(call("POST", "/api/access-tokens", carol, createBody("ab", null, 30)).status()).isEqualTo(400);
        assertThat(call("POST", "/api/access-tokens", carol, createBody("too long", null, 366)).status()).isEqualTo(400);
        assertThat(call("POST", "/api/access-tokens", carol, createBody("no expiry", null, 0)).status()).isEqualTo(400);
        assertThat(call("POST", "/api/access-tokens", carol, createBody("bad scope", "root", 30)).status())
                .isEqualTo(400);
        assertThat(call("POST", "/api/access-tokens", carol, createBody("dupe name", null, 30)).status()).isEqualTo(201);
        Resp dupe = call("POST", "/api/access-tokens", carol, createBody("Dupe Name", null, 30));
        assertThat(dupe.status()).isEqualTo(409);
        assertThat(dupe.json().get("message").asText()).contains("already");
    }

    @Test
    @DisplayName("anonymous callers and forged JWTs are rejected")
    void unauthenticated() throws Exception {
        assertThat(call("GET", "/api/access-tokens", null, null).status()).isEqualTo(401);
        assertThat(call("GET", "/api/access-tokens", "eyJhbGciOiJSUzI1NiJ9.e30.forged", null).status()).isEqualTo(401);
    }

    // ── View-protected endpoints (interactive LLM, search, app logs) ──────────────

    private record Protected(String method, String path, String body) {
        @Override
        public String toString() {
            return method + " " + path;
        }
    }

    static List<Protected> viewProtected() {
        String json = "{}";
        return List.of(
                new Protected("POST", "/api/llm/prompt", "{\"prompt\":\"\"}"),
                new Protected("POST", "/api/llm/prompt/sync", "{\"prompt\":\"\"}"),
                new Protected("POST", "/api/incident-search", json),
                new Protected("POST", "/api/orbit-output-search", json),
                new Protected("POST", "/api/orbit-output-search/analyze", json),
                new Protected("POST", "/api/query/orbit-logs",
                        "{\"from\":\"2026-11-01T00:00:00Z\",\"to\":\"2026-11-02T00:00:00Z\"}"),
                new Protected("GET", "/api/monitoring/loki/logs-for-app?labelKey=app&labelValue=x&minutes=1&maxLines=1",
                        null));
    }

    /**
     * Status only: returns once headers arrive and closes the stream, so an authorized SSE endpoint that
     * keeps streaming cannot stall the test. A rejected request must never be a started event stream.
     */
    private static int status(Protected p, String bearer) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder().uri(URI.create("http://127.0.0.1:" + port + "/orbit" + p.path()))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .method(p.method(), p.body() == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(p.body()));
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        HttpResponse<java.io.InputStream> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (java.io.InputStream ignored = r.body()) {
            int code = r.statusCode();
            if (code == 401 || code == 403) {
                assertThat(r.headers().firstValue("Content-Type").orElse("")).doesNotContain("text/event-stream");
            }
            return code;
        }
    }

    /** Creates a token for a management user with the given scope (null = identity only) and returns its value. */
    private static String pat(String ownerJwt, String name, String scope) throws Exception {
        Resp created = call("POST", "/api/access-tokens", ownerJwt, createBody(name, scope, 30));
        assertThat(created.status()).isEqualTo(201);
        return created.json().get("value").asText();
    }

    @ParameterizedTest(name = "anonymous, forged and expired credentials get 401: {0}")
    @MethodSource("viewProtected")
    void viewEndpointsRejectUnauthenticated(Protected p) throws Exception {
        assertThat(status(p, null)).isEqualTo(401);
        assertThat(status(p, "eyJhbGciOiJSUzI1NiJ9.e30.forged")).isEqualTo(401);
        assertThat(status(p, "orbpat_" + "x".repeat(43))).isEqualTo(401);
        assertThat(status(p, jwt("old-id", "old", -60_000, "orbitViewer"))).isEqualTo(401);
    }

    @ParameterizedTest(name = "no ORBIT role / no view scope gets 403: {0}")
    @MethodSource("viewProtected")
    void viewEndpointsRejectCallersWithoutViewRight(Protected p) throws Exception {
        assertThat(status(p, jwt("norole-id", "norole", "some-other-role"))).isEqualTo(403);
        assertThat(status(p, jwt("empty-id", "empty"))).isEqualTo(403);
        String identityOnly = pat(jwt("noscope-id", "noscope", "some-other-role"), "no scopes " + p.hashCode(), null);
        assertThat(status(p, identityOnly)).isEqualTo(403);
    }

    @ParameterizedTest(name = "viewer, editor, admin and legacy roles pass: {0}")
    @MethodSource("viewProtected")
    void viewEndpointsAcceptOrbitRoles(Protected p) throws Exception {
        for (String role : List.of("orbitViewer", "orbitEditor", "orbitAdmin", "orbitManagement")) {
            assertThat(status(p, jwt(role + "-id", role, role))).as(role).isNotIn(401, 403);
        }
    }

    @ParameterizedTest(name = "PATs with view:read, manage:read or manage:write pass: {0}")
    @MethodSource("viewProtected")
    void viewEndpointsAcceptViewScopedTokens(Protected p) throws Exception {
        // One owner per endpoint: three tokens each would exceed the per-user token limit otherwise.
        String owner = jwt("patowner-" + p.hashCode() + "-id", "patowner" + p.hashCode(), "orbitManagement");
        for (String scope : List.of("view:read", "manage:read", "manage:write")) {
            String token = pat(owner, scope + " " + p.hashCode(), scope);
            assertThat(status(p, token)).as(scope).isNotIn(401, 403);
        }
    }

    @Test
    @DisplayName("view access does not widen management access")
    void viewDoesNotGrantManagement() throws Exception {
        String viewer = jwt("viewer-id", "viewer", "orbitViewer");
        assertThat(call("GET", "/api/monitoring/config", viewer, null).status()).isEqualTo(403);
        String viewToken = pat(jwt("vowner-id", "vowner", "orbitManagement"), "view only", "view:read");
        assertThat(call("GET", "/api/monitoring/config", viewToken, null).status()).isEqualTo(403);
    }

    @ParameterizedTest(name = "kept-public GET stays anonymous: {0}")
    @MethodSource("keptPublic")
    void keptPublicEndpointsStayAnonymous(String path) throws Exception {
        assertThat(status(new Protected("GET", path, null), null)).isNotIn(401, 403);
    }

    static List<String> keptPublic() {
        return List.of("/api/llm/models", "/api/status", "/api/agents/executions", "/api/agents/flows",
                "/api/monitoring/status", "/api/monitoring/loki/labels", "/api/monitoring/loki/stream",
                "/swagger-ui/index.html");
    }

    // ── never-expiring tokens ──────────────────────────────────────────────────

    private static String unlimitedBody(String name, String extra) {
        return "{\"name\":\"" + name + "\",\"scopes\":[\"manage:read\"],\"unlimited\":true" + extra + "}";
    }

    @Test
    @DisplayName("create with unlimited=true: no expiry, ACTIVE, usable; rotate with {} preserves it")
    void unlimitedLifecycle() throws Exception {
        String dave = jwt("dave-id", "dave", "orbitManagement");

        Resp created = call("POST", "/api/access-tokens", dave, unlimitedBody("forever", ""));
        assertThat(created.status()).isEqualTo(201);
        JsonNode view = created.json().get("token");
        assertThat(view.path("expiresAt").isNull()).isTrue();
        assertThat(view.get("status").asText()).isEqualTo("ACTIVE");
        String id = view.get("id").asText();
        assertThat(call("GET", "/api/monitoring/config", created.json().get("value").asText(), null).status())
                .isNotIn(401, 403);

        Resp rotated = call("POST", "/api/access-tokens/" + id + "/rotate", dave, "{}");
        assertThat(rotated.status()).isEqualTo(200);
        assertThat(rotated.json().get("token").path("expiresAt").isNull()).isTrue();
        assertThat(rotated.json().get("token").get("status").asText()).isEqualTo("ACTIVE");
        assertThat(call("GET", "/api/monitoring/config", rotated.json().get("value").asText(), null).status())
                .isNotIn(401, 403);
        assertThat(call("GET", "/api/access-tokens", dave, null).json().get(0).path("expiresAt").isNull()).isTrue();
    }

    @Test
    @DisplayName("rotate with {} keeps a dated expiry; explicit days re-dates; unlimited=true clears it")
    void rotateLifetimeOutcomes() throws Exception {
        String erin = jwt("erin-id", "erin", "orbitManagement");
        JsonNode created = call("POST", "/api/access-tokens", erin, createBody("dated", "manage:read", 45))
                .json().get("token");
        String id = created.get("id").asText();
        // baseline from the list (the stored value; the DB keeps microseconds, the create response nanos)
        String expiry = call("GET", "/api/access-tokens", erin, null).json().get(0).get("expiresAt").asText();

        Resp kept = call("POST", "/api/access-tokens/" + id + "/rotate", erin, "{}");
        assertThat(kept.json().get("token").get("expiresAt").asText()).isEqualTo(expiry);
        Resp noBody = call("POST", "/api/access-tokens/" + id + "/rotate", erin, null);
        assertThat(noBody.json().get("token").get("expiresAt").asText()).isEqualTo(expiry);

        Resp redated = call("POST", "/api/access-tokens/" + id + "/rotate", erin, "{\"expiresInDays\":10}");
        assertThat(redated.json().get("token").get("expiresAt").asText()).isNotEqualTo(expiry);

        Resp nulled = call("POST", "/api/access-tokens/" + id + "/rotate", erin, "{\"unlimited\":true}");
        assertThat(nulled.status()).isEqualTo(200);
        assertThat(nulled.json().get("token").path("expiresAt").isNull()).isTrue();
    }

    @Test
    @DisplayName("unlimited together with expiresInDays is a 400 on create and rotate")
    void unlimitedMutuallyExclusive() throws Exception {
        String frank = jwt("frank-id", "frank", "orbitManagement");
        assertThat(call("POST", "/api/access-tokens", frank, unlimitedBody("both", ",\"expiresInDays\":30")).status())
                .isEqualTo(400);
        String id = call("POST", "/api/access-tokens", frank, createBody("dated", null, 30))
                .json().get("token").get("id").asText();
        assertThat(call("POST", "/api/access-tokens/" + id + "/rotate", frank,
                "{\"unlimited\":true,\"expiresInDays\":30}").status()).isEqualTo(400);
        assertThat(call("POST", "/api/access-tokens", frank,
                "{\"name\":\"nolife\",\"scopes\":[],\"unlimited\":false}").status()).isEqualTo(400);
        assertThat(call("GET", "/api/access-tokens", frank, null).json()).hasSize(1);
    }

    @Test
    @DisplayName("/options reports unlimitedLifetimeAllowed")
    void optionsFlag() throws Exception {
        String gina = jwt("gina-id", "gina", "orbitManagement");
        assertThat(call("GET", "/api/access-tokens/options", gina, null).json().get("unlimitedLifetimeAllowed")
                .asBoolean()).isTrue();
        AccessTokenProperties props = application.getBean(AccessTokenProperties.class);
        props.setUnlimitedLifetimeAllowed(false);
        try {
            assertThat(call("GET", "/api/access-tokens/options", gina, null).json().get("unlimitedLifetimeAllowed")
                    .asBoolean()).isFalse();
            assertThat(call("POST", "/api/access-tokens", gina, unlimitedBody("disabled", "")).status())
                    .isEqualTo(400);
        } finally {
            props.setUnlimitedLifetimeAllowed(true);
        }
    }

    // ── usage journal ──────────────────────────────────────────────────────────

    private static org.springframework.jdbc.core.JdbcTemplate orbitJdbc() {
        return application.getBean("orbitJdbcTemplate", org.springframework.jdbc.core.JdbcTemplate.class);
    }

    private static List<Map<String, Object>> journal(String where, Object... args) throws Exception {
        // The row is written on the request thread; poll briefly so the assertion is not racy.
        List<Map<String, Object>> rows = List.of();
        for (int i = 0; i < 20; i++) {
            rows = orbitJdbc().queryForList("SELECT * FROM access_token_usage WHERE " + where + " ORDER BY id", args);
            if (!rows.isEmpty()) {
                break;
            }
            Thread.sleep(100);
        }
        return rows;
    }

    @Test
    @DisplayName("PAT requests leave exactly one journal row each (200, 403, 401); in-memory mode journals nothing")
    void usageJournal() throws Exception {
        String hank = jwt("hank-id", "hank", "orbitManagement");
        Resp readToken = call("POST", "/api/access-tokens", hank, createBody("journal read", "manage:read", 30));
        String value = readToken.json().get("value").asText();
        String id = readToken.json().get("token").get("id").asText();

        int ok = call("GET", "/api/monitoring/config", value, null).status();
        int denied = call("POST", "/api/access-tokens", value, createBody("nope nope", "manage:read", 30)).status();
        assertThat(denied).isEqualTo(403);
        String unknown = "orbpat_journalunknowntoken";
        assertThat(call("GET", "/api/monitoring/config", unknown, null).status()).isEqualTo(401);
        // a request by a JWT (not a PAT) must not be journaled
        call("GET", "/api/access-tokens", hank, null);

        if (schema == null) {
            assertThat(application.getBean(AccessTokenUsageStore.class).isActive()).isFalse();
            return;
        }
        Thread.sleep(300);
        var rows = journal("token_id = ?::uuid", id);
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0).get("owner_sub")).isEqualTo("hank-id");
        assertThat(rows.get(0).get("method")).isEqualTo("GET");
        assertThat(rows.get(0).get("path")).isEqualTo("/orbit/api/monitoring/config");
        assertThat(rows.get(0).get("http_status")).isEqualTo(ok);
        assertThat(rows.get(0).get("ts")).isNotNull();
        assertThat(rows.get(1).get("method")).isEqualTo("POST");
        assertThat(rows.get(1).get("path")).isEqualTo("/orbit/api/access-tokens");
        // a PAT is not accepted on /api/access-tokens (JWT only): the 403 is journaled as sent
        assertThat(rows.get(1).get("http_status")).isEqualTo(denied);

        var deniedRows = journal("display_prefix = ?", "orbpat_jour");
        assertThat(deniedRows).hasSize(1);
        assertThat(deniedRows.get(0).get("token_id")).isNull();
        assertThat(deniedRows.get(0).get("owner_sub")).isNull();
        assertThat(deniedRows.get(0).get("http_status")).isEqualTo(401);

        // rotating and deleting the token keeps its rows
        call("POST", "/api/access-tokens/" + id + "/rotate", hank, null);
        call("DELETE", "/api/access-tokens/" + id, hank, null);
        assertThat(journal("token_id = ?::uuid", id)).hasSize(2);
        // the old (rotated) secret now journals a denied row
        assertThat(call("GET", "/api/monitoring/config", value, null).status()).isEqualTo(401);
        assertThat(journal("display_prefix = ?", value.substring(0, 11))).hasSize(1);
    }
}
