package sk.innovaite.orbit.accesstoken;

import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import java.util.Set;
import java.util.function.Supplier;

/**
 * Authorization for the interactive LLM, search and app-log endpoints: a Keycloak user holding any
 * ORBIT role ({@code orbitViewer}, {@code orbitEditor}, {@code orbitAdmin} or the legacy
 * {@code orbitManagement}), or a personal access token whose effective scopes grant
 * {@code view:read}. {@code manage:read} and {@code manage:write} imply {@code view:read}.
 *
 * <p>Anonymous callers get 401 and authenticated callers without a qualifying role or scope get 403;
 * the authentication entry point and access-denied handler map the {@code false} decision to either.</p>
 */
public class ViewAccess implements AuthorizationManager<RequestAuthorizationContext> {

    static final Set<String> ROLE_AUTHORITIES = Set.of(
            "ROLE_orbitViewer",
            "ROLE_orbitEditor",
            "ROLE_orbitAdmin",
            "ROLE_" + AccessTokenService.MANAGEMENT_ROLE);

    @Override
    public AuthorizationDecision authorize(Supplier<? extends Authentication> authentication, RequestAuthorizationContext context) {
        Authentication auth = authentication.get();
        if (auth == null || auth instanceof AnonymousAuthenticationToken || !auth.isAuthenticated()) {
            return new AuthorizationDecision(false);
        }
        if (auth instanceof PatAuthenticationToken pat) {
            return new AuthorizationDecision(patAllows(pat));
        }
        boolean hasRole = auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(ROLE_AUTHORITIES::contains);
        return new AuthorizationDecision(hasRole);
    }

    static boolean patAllows(PatAuthenticationToken pat) {
        Set<AccessTokenScope> scopes = pat.getScopes();
        return scopes.contains(AccessTokenScope.VIEW_READ)
                || scopes.contains(AccessTokenScope.MANAGE_READ)
                || scopes.contains(AccessTokenScope.MANAGE_WRITE);
    }
}
