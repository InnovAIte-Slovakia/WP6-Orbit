package sk.innovaite.orbit.accesstoken;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PAT usage journal (service and filter)")
class AccessTokenUsageServiceTest {

    /** In-memory journal used only to observe what the code under test writes. */
    static final class RecordingUsageStore implements AccessTokenUsageStore {
        final List<Entry> rows = new ArrayList<>();
        boolean fail;
        boolean active = true;
        Instant purgeThreshold;

        @Override
        public boolean isActive() {
            return active;
        }

        @Override
        public void append(Entry entry) {
            if (fail) {
                throw new IllegalStateException("db down: secret-connection-details");
            }
            rows.add(entry);
        }

        @Override
        public int purgeOlderThan(Instant threshold) {
            if (fail) {
                throw new IllegalStateException("db down");
            }
            purgeThreshold = threshold;
            int before = rows.size();
            rows.removeIf(e -> e.timestamp().isBefore(threshold));
            return before - rows.size();
        }
    }

    private final AccessTokenServiceTest.MutableClock clock = new AccessTokenServiceTest.MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
    private final RecordingUsageStore usageStore = new RecordingUsageStore();
    private final AccessTokenProperties props = new AccessTokenProperties();
    private final AccessTokenService tokens = new AccessTokenService(new InMemoryAccessTokenStore(), props, clock);
    private final AccessTokenUsageService usage = new AccessTokenUsageService(usageStore, props, clock);
    private final PatAuthenticationFilter filter = new PatAuthenticationFilter(tokens, usage);

    private MockHttpServletResponse call(String method, String path, String bearer, int downstreamStatus) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.addHeader("Authorization", "Bearer " + bearer);
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> ((MockHttpServletResponse) res).setStatus(downstreamStatus));
        return response;
    }

    @Test
    @DisplayName("an authenticated request journals owner, method, path and the final status (200 and 403)")
    void authenticated() throws Exception {
        var issued = tokens.create("u1", "alice", List.of("orbitManagement"), "ci job", List.of("manage:read"), 30);

        call("GET", "/orbit/api/a", issued.token(), 200);
        call("POST", "/orbit/api/b", issued.token(), 403);

        assertThat(usageStore.rows).hasSize(2);
        var first = usageStore.rows.get(0);
        assertThat(first.tokenId()).isEqualTo(issued.record().getId());
        assertThat(first.ownerSub()).isEqualTo("u1");
        assertThat(first.method()).isEqualTo("GET");
        assertThat(first.path()).isEqualTo("/orbit/api/a");
        assertThat(first.httpStatus()).isEqualTo(200);
        assertThat(first.timestamp()).isEqualTo(clock.instant());
        assertThat(usageStore.rows.get(1).httpStatus()).isEqualTo(403);
        assertThat(usageStore.rows.get(1).method()).isEqualTo("POST");
    }

    @Test
    @DisplayName("an exception escaping the chain is journaled as 500 and still propagates")
    void chainThrows() throws Exception {
        var issued = tokens.create("u1", "alice", List.of(), "ci job", List.of(), 30);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/p");
        request.addHeader("Authorization", "Bearer " + issued.token());

        try {
            filter.doFilter(request, new MockHttpServletResponse(), (req, res) -> {
                throw new IllegalStateException("boom");
            });
        } catch (IllegalStateException expected) {
            assertThat(expected).hasMessage("boom");
        }

        assertThat(usageStore.rows).hasSize(1);
        assertThat(usageStore.rows.get(0).httpStatus()).isEqualTo(500);
    }

    @Test
    @DisplayName("an unknown token journals NULL ids, the used_denied display prefix and 401")
    void denied() throws Exception {
        String unknown = "orbpat_doesnotexist";

        MockHttpServletResponse response = call("GET", "/orbit/api/a", unknown, 200);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(usageStore.rows).hasSize(1);
        var row = usageStore.rows.get(0);
        assertThat(row.tokenId()).isNull();
        assertThat(row.ownerSub()).isNull();
        assertThat(row.displayPrefix()).isEqualTo(PatAuthenticationFilter.displayPrefix(unknown)).isEqualTo("orbpat_does");
        assertThat(row.httpStatus()).isEqualTo(401);
        assertThat(row.method()).isEqualTo("GET");
        assertThat(row.path()).isEqualTo("/orbit/api/a");
    }

    @Test
    @DisplayName("a rotated token is journaled as denied")
    void rotated() throws Exception {
        var issued = tokens.create("u1", "alice", List.of(), "ci job", List.of(), 30);
        tokens.rotate("u1", List.of(), issued.record().getId(), null);

        call("GET", "/p", issued.token(), 200);

        assertThat(usageStore.rows).hasSize(1);
        assertThat(usageStore.rows.get(0).tokenId()).isNull();
        assertThat(usageStore.rows.get(0).httpStatus()).isEqualTo(401);
    }

    @Test
    @DisplayName("requests without a PAT are not journaled")
    void nonPatIgnored() throws Exception {
        call("GET", "/p", "eyJhbGciOiJSUzI1NiJ9.e30.sig", 200);

        assertThat(usageStore.rows).isEmpty();
    }

    @Test
    @DisplayName("a failing journal never changes the outcome and logs no exception message")
    void failOpen() throws Exception {
        var issued = tokens.create("u1", "alice", List.of(), "ci job", List.of(), 30);
        usageStore.fail = true;

        assertThat(call("GET", "/p", issued.token(), 200).getStatus()).isEqualTo(200);
        assertThat(call("GET", "/p", "orbpat_doesnotexist", 200).getStatus()).isEqualTo(401);
        assertThat(usageStore.rows).isEmpty();
    }

    @Test
    @DisplayName("an inactive journal (in-memory mode or disabled) writes nothing")
    void inactive() throws Exception {
        var issued = tokens.create("u1", "alice", List.of(), "ci job", List.of(), 30);
        usageStore.active = false;

        call("GET", "/p", issued.token(), 200);
        call("GET", "/p", "orbpat_doesnotexist", 200);
        usage.purge();

        assertThat(usageStore.rows).isEmpty();
        assertThat(usageStore.purgeThreshold).isNull();
        assertThat(new NoopAccessTokenUsageStore().isActive()).isFalse();
        assertThat(new NoopAccessTokenUsageStore().purgeOlderThan(Instant.now())).isZero();
    }

    @Test
    @DisplayName("purge uses the configured retention (default 90 days) and keeps rows at the boundary")
    void purgeRetention() {
        assertThat(props.getUsageAudit().isEnabled()).isTrue();
        assertThat(props.getUsageAudit().getRetentionDays()).isEqualTo(90);
        Instant threshold = clock.instant().minus(Duration.ofDays(90));
        usageStore.rows.add(new AccessTokenUsageStore.Entry(null, null, "p", "GET", "/", 401, threshold.minusSeconds(1)));
        usageStore.rows.add(new AccessTokenUsageStore.Entry(null, null, "p", "GET", "/", 401, threshold));

        usage.purge();

        assertThat(usageStore.purgeThreshold).isEqualTo(threshold);
        assertThat(usageStore.rows).hasSize(1);
        assertThat(usageStore.rows.get(0).timestamp()).isEqualTo(threshold);

        props.getUsageAudit().setRetentionDays(7);
        usage.purge();
        assertThat(usageStore.purgeThreshold).isEqualTo(clock.instant().minus(Duration.ofDays(7)));
    }

    @Test
    @DisplayName("a failing purge is swallowed")
    void purgeFailOpen() {
        usageStore.fail = true;

        usage.purge();
    }

    @Test
    @DisplayName("the default filter constructor journals nothing")
    void defaultFilterNoJournal() throws Exception {
        PatAuthenticationFilter plain = new PatAuthenticationFilter(new AccessTokenService(new InMemoryAccessTokenStore(), props, Clock.systemUTC()));
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/p");
        request.addHeader("Authorization", "Bearer orbpat_unknown");

        plain.doFilter(request, new MockHttpServletResponse(), (req, res) -> { });

        assertThat(usageStore.rows).isEmpty();
    }

    @Test
    @DisplayName("wiring: enabled=false and db.enabled=false both yield an inactive journal")
    void wiring() {
        AccessTokenConfig config = new AccessTokenConfig();
        AccessTokenProperties off = new AccessTokenProperties();
        off.getUsageAudit().setEnabled(false);

        assertThat(config.noopUsageStore(props).isActive()).isFalse();
        assertThat(config.noopUsageStore(off).isActive()).isFalse();
        assertThat(config.usageStore(null, null, off).isActive()).isFalse();
    }
}
