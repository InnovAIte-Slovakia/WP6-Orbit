package sk.innovaite.orbit.accesstoken;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("PatAuthenticationFilter and ManagementAccess")
class PatAuthenticationFilterTest {

    private AccessTokenService service;
    private PatAuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        service = new AccessTokenService(new InMemoryAccessTokenStore(), new AccessTokenProperties(), Clock.systemUTC());
        filter = new PatAuthenticationFilter(service);
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletResponse run(MockHttpServletRequest request, AtomicReference<Object> seen) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        jakarta.servlet.FilterChain chain = (req, res) ->
                seen.set(SecurityContextHolder.getContext().getAuthentication());
        filter.doFilter(request, response, chain);
        return response;
    }

    private MockHttpServletRequest request(String method, String authHeader) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, "/api/agents/manage/flows");
        if (authHeader != null) {
            r.addHeader("Authorization", authHeader);
        }
        return r;
    }

    @Test
    @DisplayName("valid token authenticates with its scopes and clears the context afterwards")
    void valid() throws Exception {
        var issued = service.create("u1", "alice", List.of("orbitManagement"), "cijob", List.of("manage:read"), 30);
        AtomicReference<Object> seen = new AtomicReference<>();

        MockHttpServletResponse response = run(request("GET", "Bearer " + issued.token()), seen);

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(seen.get()).isInstanceOf(PatAuthenticationToken.class);
        PatAuthenticationToken auth = (PatAuthenticationToken) seen.get();
        assertThat(auth.getName()).isEqualTo("alice");
        assertThat(auth.getScopes()).containsExactly(AccessTokenScope.MANAGE_READ);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    @DisplayName("unknown or malformed orbpat_ token gets 401 and never reaches the chain")
    void invalid() throws Exception {
        AtomicReference<Object> seen = new AtomicReference<>();

        MockHttpServletResponse response = run(request("GET", "Bearer orbpat_doesnotexist"), seen);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getContentAsString()).contains("Invalid or expired access token");
        assertThat(response.getHeader("WWW-Authenticate")).contains("invalid_token");
        assertThat(seen.get()).isNull();
    }

    @Test
    @DisplayName("an unavailable store answers 503 (retry later), not 401")
    void storeUnavailable() throws Exception {
        AccessTokenServiceTest.FailingStore failing = new AccessTokenServiceTest.FailingStore();
        failing.setFail(true);
        filter = new PatAuthenticationFilter(new AccessTokenService(failing, new AccessTokenProperties(), Clock.systemUTC()));
        AtomicReference<Object> seen = new AtomicReference<>();

        MockHttpServletResponse response = run(request("GET", "Bearer orbpat_somevalue"), seen);

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("30");
        assertThat(response.getContentAsString()).contains("try again later");
        assertThat(seen.get()).isNull();
    }

    @Test
    @DisplayName("JWT-shaped bearer and missing header are passed on untouched")
    void passThrough() throws Exception {
        AtomicReference<Object> seen = new AtomicReference<>("untouched");

        assertThat(run(request("GET", "Bearer eyJhbGciOiJSUzI1NiJ9.e30.sig"), seen).getStatus()).isEqualTo(200);
        assertThat(seen.get()).isNull();
        assertThat(run(request("GET", null), seen).getStatus()).isEqualTo(200);
        assertThat(PatAuthenticationFilter.extractToken(request("GET", "Basic orbpat_abc"))).isNull();
    }

    @Test
    @DisplayName("token in a query parameter is ignored")
    void queryParamIgnored() throws Exception {
        var issued = service.create("u1", "alice", List.of("orbitManagement"), "cijob", List.of("manage:write"), 30);
        MockHttpServletRequest r = request("GET", null);
        r.setParameter("access_token", issued.token());
        AtomicReference<Object> seen = new AtomicReference<>("untouched");

        run(r, seen);

        assertThat(seen.get()).isNull();
    }

    @Test
    @DisplayName("read scope allows GET only, write scope allows everything, no scope allows nothing")
    void managementAccessByScope() {
        PatAuthenticationToken read = pat(AccessTokenScope.MANAGE_READ);
        PatAuthenticationToken write = pat(AccessTokenScope.MANAGE_WRITE);
        PatAuthenticationToken none = new PatAuthenticationToken(
                new PatAuthenticationToken.PatPrincipal("t", "u", "n"), java.util.Set.of());

        assertThat(ManagementAccess.patAllows(read, request("GET", null))).isTrue();
        assertThat(ManagementAccess.patAllows(read, request("HEAD", null))).isTrue();
        assertThat(ManagementAccess.patAllows(read, request("POST", null))).isFalse();
        assertThat(ManagementAccess.patAllows(read, request("PUT", null))).isFalse();
        assertThat(ManagementAccess.patAllows(read, request("DELETE", null))).isFalse();
        assertThat(ManagementAccess.patAllows(write, request("DELETE", null))).isTrue();
        assertThat(ManagementAccess.patAllows(write, request("GET", null))).isTrue();
        assertThat(ManagementAccess.patAllows(none, request("GET", null))).isFalse();
    }

    @Test
    @DisplayName("keycloak user needs the orbitManagement role")
    void managementAccessByRole() {
        ManagementAccess access = new ManagementAccess();
        var ctx = new org.springframework.security.web.access.intercept.RequestAuthorizationContext(request("PUT", null));
        var manager = new org.springframework.security.authentication.TestingAuthenticationToken(
                "u", "p", "ROLE_orbitManagement");
        var plain = new org.springframework.security.authentication.TestingAuthenticationToken("u", "p", "ROLE_other");

        assertThat(access.authorize(() -> manager, ctx).isGranted()).isTrue();
        assertThat(access.authorize(() -> plain, ctx).isGranted()).isFalse();
        assertThat(access.authorize(() -> null, ctx).isGranted()).isFalse();
        assertThat(access.authorize(() -> pat(AccessTokenScope.MANAGE_READ), ctx).isGranted()).isFalse();
        assertThat(access.authorize(() -> pat(AccessTokenScope.MANAGE_WRITE), ctx).isGranted()).isTrue();
    }

    private static PatAuthenticationToken pat(AccessTokenScope scope) {
        return new PatAuthenticationToken(new PatAuthenticationToken.PatPrincipal("t", "u", "n"),
                java.util.Set.of(scope));
    }
}
