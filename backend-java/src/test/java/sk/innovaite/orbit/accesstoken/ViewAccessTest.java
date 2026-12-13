package sk.innovaite.orbit.accesstoken;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import java.util.EnumSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("ViewAccess")
class ViewAccessTest {

    private final ViewAccess access = new ViewAccess();
    private final RequestAuthorizationContext context =
            new RequestAuthorizationContext(new MockHttpServletRequest("POST", "/api/query/orbit-logs"));

    private boolean granted(Authentication auth) {
        return java.util.Objects.requireNonNull(access.authorize(() -> auth, context)).isGranted();
    }

    private static Authentication jwtUser(String... roles) {
        String[] authorities = java.util.Arrays.stream(roles).map(r -> "ROLE_" + r).toArray(String[]::new);
        return new UsernamePasswordAuthenticationToken("user", "n/a", AuthorityUtils.createAuthorityList(authorities));
    }

    private static PatAuthenticationToken pat(AccessTokenScope... scopes) {
        Set<AccessTokenScope> set = scopes.length == 0 ? EnumSet.noneOf(AccessTokenScope.class)
                : EnumSet.copyOf(java.util.List.of(scopes));
        return new PatAuthenticationToken(new PatAuthenticationToken.PatPrincipal("t1", "sub", "alice"), set);
    }

    @Test
    @DisplayName("JWT with orbitViewer, orbitEditor, orbitAdmin or legacy orbitManagement is allowed")
    void jwtRolesAllowed() {
        assertThat(granted(jwtUser("orbitViewer"))).isTrue();
        assertThat(granted(jwtUser("orbitEditor"))).isTrue();
        assertThat(granted(jwtUser("orbitAdmin"))).isTrue();
        assertThat(granted(jwtUser(AccessTokenService.MANAGEMENT_ROLE))).isTrue();
    }

    @Test
    @DisplayName("JWT without an ORBIT role is denied")
    void jwtWithoutRoleDenied() {
        assertThat(granted(jwtUser("offline_access", "uma_authorization"))).isFalse();
        assertThat(granted(jwtUser())).isFalse();
    }

    @Test
    @DisplayName("PAT with view:read is allowed")
    void patViewRead() {
        assertThat(granted(pat(AccessTokenScope.VIEW_READ))).isTrue();
    }

    @Test
    @DisplayName("PAT with only manage:read or manage:write is allowed through the hierarchy")
    void patHierarchy() {
        assertThat(granted(pat(AccessTokenScope.MANAGE_READ))).isTrue();
        assertThat(granted(pat(AccessTokenScope.MANAGE_WRITE))).isTrue();
    }

    @Test
    @DisplayName("PAT with no scopes is denied")
    void patNoScopes() {
        assertThat(granted(pat())).isFalse();
    }

    @Test
    @DisplayName("anonymous, null and unauthenticated principals are denied")
    void anonymousDenied() {
        Authentication anonymous = new AnonymousAuthenticationToken("key", "anonymousUser",
                AuthorityUtils.createAuthorityList("ROLE_ANONYMOUS", "ROLE_orbitViewer"));
        assertThat(granted(anonymous)).isFalse();
        assertThat(granted(null)).isFalse();
        TestingAuthenticationToken unauthenticated =
                new TestingAuthenticationToken("u", "p", "ROLE_orbitViewer");
        unauthenticated.setAuthenticated(false);
        assertThat(granted(unauthenticated)).isFalse();
    }
}
