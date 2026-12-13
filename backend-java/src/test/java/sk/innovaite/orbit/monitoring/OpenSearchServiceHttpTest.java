package sk.innovaite.orbit.monitoring;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import sk.innovaite.orbit.config.MonitoringProperties;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exercises {@link OpenSearchService} over the shared JDK HttpClient against a local stub server. */
class OpenSearchServiceHttpTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant FROM = Instant.parse("2026-01-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-01-01T00:15:00Z");

    private HttpServer server;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastMethod = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicReference<String> response = new AtomicReference<>("{}");

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastPath.set(exchange.getRequestURI().getRawPath());
            lastMethod.set(exchange.getRequestMethod());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] out = response.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status.get(), out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    private OpenSearchService service(String username, String password, String apiKey) {
        MonitoringProperties props = new MonitoringProperties();
        MonitoringProperties.OpenSearchProps cfg = props.getOpenSearch();
        cfg.setEnabled(true);
        cfg.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        cfg.setTimeoutSeconds(5);
        cfg.setUsername(username);
        cfg.setPassword(password);
        cfg.setApiKey(apiKey);
        return new OpenSearchService(props);
    }

    private OpenSearchService service() {
        return service("", "", "");
    }

    @Test
    void fetchRangePostsJacksonBodyAndParsesHits() throws Exception {
        response.set("""
                {"hits":{"hits":[{"_index":"logs-a-infra","_source":{
                  "@timestamp":"2026-01-01T00:05:00Z","message":"boom","severity":"error",
                  "hostname":"fw1","data_stream":{"dataset":"palo_alto"}}}]}}
                """);

        List<MonitoringEntry> entries = service().fetchRange(
                "logs-*-infra", "{\"match\":{\"message\":\"boom\"}}", FROM, TO, 25);

        assertThat(lastMethod.get()).isEqualTo("POST");
        assertThat(lastPath.get()).isEqualTo("/logs-%2A-infra/_search");
        JsonNode body = MAPPER.readTree(lastBody.get());
        assertThat(body.path("size").asInt()).isEqualTo(25);
        assertThat(body.at("/query/bool/must/0/match/message").asText()).isEqualTo("boom");
        assertThat(body.at("/query/bool/filter/0/range/@timestamp/gte").asText()).isEqualTo(FROM.toString());
        assertThat(body.at("/query/bool/filter/0/range/@timestamp/lte").asText()).isEqualTo(TO.toString());

        assertThat(entries).hasSize(1);
        assertThat(entries.get(0).getMessage()).isEqualTo("boom");
    }

    @Test
    void fetchRangeWithBlankQueryHasEmptyMust() throws Exception {
        service().fetchRange("idx", "  ", FROM, TO, 10);

        JsonNode body = MAPPER.readTree(lastBody.get());
        assertThat(body.at("/query/bool/must").isArray()).isTrue();
        assertThat(body.at("/query/bool/must")).isEmpty();
    }

    @Test
    void fetchRangeDoesNotSendInvalidOrNonObjectQuery() {
        OpenSearchService svc = service();

        assertThat(svc.fetchRange("idx", "{not json", FROM, TO, 10)).isEmpty();
        assertThat(svc.fetchRange("idx", "[1,2]", FROM, TO, 10)).isEmpty();
        assertThat(lastPath.get()).isNull();
    }

    @Test
    void buildSearchBodyRejectsInjectionAttempts() {
        OpenSearchService svc = service();

        assertThatThrownBy(() -> svc.buildSearchBody("{\"a\":1}],\"size\":999999,\"x\":[", FROM, TO, 10))
                .isInstanceOf(IOException.class);
        assertThatThrownBy(() -> svc.buildSearchBody("\"just a string\"", FROM, TO, 10))
                .isInstanceOf(IOException.class);
    }

    @Test
    void lenientFetchRangeSwallowsHttpErrors() {
        status.set(500);

        assertThat(service().fetchRange("idx", "{\"match_all\":{}}", FROM, TO, 10)).isEmpty();
    }

    @Test
    void searchRangeSurfacesOpenSearchReasonForInvalidQuery() {
        status.set(400);
        response.set("{\"error\":{\"root_cause\":[{\"type\":\"parsing_exception\","
                + "\"reason\":\"unknown query [bogus]\"}],\"type\":\"parsing_exception\"},\"status\":400}");

        assertThatThrownBy(() -> service().searchRange("idx", "{\"bogus\":{}}", FROM, TO, 10))
                .isInstanceOfSatisfying(OpenSearchException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getUpstreamStatus()).isEqualTo(400);
                    assertThat(e.getMessage()).contains("unknown query [bogus]");
                });
    }

    @Test
    void searchRangeRejectsInvalidQueryWithoutCallingOpenSearch() {
        assertThatThrownBy(() -> service().searchRange("idx", "{not json", FROM, TO, 10))
                .isInstanceOfSatisfying(OpenSearchException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(e.getMessage()).startsWith("Invalid OpenSearch query");
                });
        assertThat(lastPath.get()).isNull();
    }

    @Test
    void serverErrorsMapToBadGateway() {
        status.set(500);

        assertThatThrownBy(() -> service().fetchIndexNames())
                .isInstanceOfSatisfying(OpenSearchException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY));
        assertThatThrownBy(() -> service().fetchFieldNames("idx"))
                .isInstanceOfSatisfying(OpenSearchException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY));
    }

    @Test
    void rejectedCredentialsGiveClearMessageWithoutLeakingSecrets() {
        status.set(401);

        assertThatThrownBy(() -> service("user", "s3cret-pass", "").fetchIndexNames())
                .isInstanceOfSatisfying(OpenSearchException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(e.getMessage()).contains("credentials").contains("401");
                    assertThat(e.getMessage()).doesNotContain("s3cret-pass").doesNotContain("127.0.0.1");
                });
    }

    @Test
    void unreachableHostMapsToBadGatewayWithoutUrl() {
        OpenSearchService svc = service();
        server.stop(0);

        assertThatThrownBy(svc::fetchIndexNames)
                .isInstanceOfSatisfying(OpenSearchException.class, e -> {
                    assertThat(e.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
                    assertThat(e.getMessage()).startsWith("Cannot reach OpenSearch")
                            .doesNotContain("127.0.0.1");
                });
    }

    @Test
    void fetchFieldValuesReportsReasonWhenNeitherFieldNorKeywordIsAggregatable() {
        status.set(400);
        response.set("{\"error\":{\"reason\":\"Text fields are not optimised\"}}");

        assertThatThrownBy(() -> service().fetchFieldValues("idx", "message"))
                .isInstanceOfSatisfying(OpenSearchException.class,
                        e -> assertThat(e.getMessage()).contains("Text fields are not optimised"));
    }

    @Test
    void basicAuthHeaderIsSent() {
        service("user", "pass", "").fetchIndexNames();

        assertThat(lastAuth.get()).isEqualTo("Basic dXNlcjpwYXNz");
    }

    @Test
    void apiKeyTakesPrecedenceOverBasic() {
        service("user", "pass", "abc123").fetchIndexNames();

        assertThat(lastAuth.get()).isEqualTo("ApiKey abc123");
    }

    @Test
    void noAuthHeaderWhenNoCredentials() {
        service().fetchIndexNames();

        assertThat(lastAuth.get()).isNull();
    }

    @Test
    void fetchIndexNamesFiltersHiddenAndSorts() {
        response.set("[{\"index\":\"logs-b\"},{\"index\":\".kibana\"},{\"index\":\"logs-a\"}]");

        assertThat(service().fetchIndexNames()).containsExactly("logs-a", "logs-b");
        assertThat(lastPath.get()).isEqualTo("/_cat/indices");
        assertThat(lastMethod.get()).isEqualTo("GET");
    }

    @Test
    void fetchFieldNamesReadsMapping() {
        response.set("{\"idx\":{\"mappings\":{\"properties\":{\"host\":{\"type\":\"keyword\"},"
                + "\"message\":{\"type\":\"text\",\"fields\":{\"keyword\":{\"type\":\"keyword\"}}}}}}}");

        assertThat(service().fetchFieldNames("logs-*")).containsExactly("host", "message");
        assertThat(lastPath.get()).isEqualTo("/logs-%2A/_mapping");
    }

    @Test
    void fetchFieldValuesFallsBackToKeywordSubfield() {
        AtomicInteger calls = new AtomicInteger();
        server.removeContext("/");
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean keyword = body.contains("\"message.keyword\"");
            calls.incrementAndGet();
            String json = keyword
                    ? "{\"aggregations\":{\"values\":{\"buckets\":[{\"key\":\"a\"},{\"key\":\"b\"}]}}}"
                    : "{\"error\":\"fielddata disabled\"}";
            byte[] out = json.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(keyword ? 200 : 400, out.length);
            exchange.getResponseBody().write(out);
            exchange.close();
        });

        assertThat(service().fetchFieldValues("idx", "message")).containsExactly("a", "b");
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test
    void disabledOrUnconfiguredDoesNoHttp() {
        MonitoringProperties props = new MonitoringProperties();
        props.getOpenSearch().setEnabled(false);
        props.getOpenSearch().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        OpenSearchService svc = new OpenSearchService(props);

        assertThat(svc.fetchRange("idx", "{}", FROM, TO, 1)).isEmpty();
        assertThatThrownBy(svc::fetchIndexNames)
                .isInstanceOfSatisfying(OpenSearchException.class,
                        e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE));
        assertThatThrownBy(() -> svc.searchRange("idx", "{}", FROM, TO, 1))
                .isInstanceOf(OpenSearchException.class);
        assertThat(lastPath.get()).isNull();
    }
}
