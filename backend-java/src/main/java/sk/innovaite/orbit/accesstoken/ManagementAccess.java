package sk.innovaite.orbit.accesstoken;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpMethod;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.authorization.AuthorizationManager;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.web.access.intercept.RequestAuthorizationContext;

import java.util.function.Supplier;

/**
 * Authorization for the management endpoints: a Keycloak user with the {@code orbitManagement}
 * role, or a personal access token whose scopes cover the HTTP method
 * ({@code manage:read} for GET/HEAD/OPTIONS, {@code manage:write} for everything else).
 */
public class ManagementAccess implements AuthorizationManager<RequestAuthorizationContext> {

    private static final String ROLE_AUTHORITY = "ROLE_" + AccessTokenService.MANAGEMENT_ROLE;

    @Override
    public AuthorizationDecision authorize(Supplier<? extends Authentication> authentication, RequestAuthorizationContext context) {
        Authentication auth = authentication.get();
        if (auth == null || !auth.isAuthenticated()) {
            return new AuthorizationDecision(false);
        }
        if (auth instanceof PatAuthenticationToken pat) {
            return new AuthorizationDecision(patAllows(pat, context.getRequest()));
        }
        boolean hasRole = auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .anyMatch(ROLE_AUTHORITY::equals);
        return new AuthorizationDecision(hasRole);
    }

    static boolean patAllows(PatAuthenticationToken pat, HttpServletRequest request) {
        if (pat.getScopes().contains(AccessTokenScope.MANAGE_WRITE)) {
            return true;
        }
        return isReadOnly(request.getMethod()) && pat.getScopes().contains(AccessTokenScope.MANAGE_READ);
    }

    private static boolean isReadOnly(String method) {
        HttpMethod m = HttpMethod.valueOf(method);
        return HttpMethod.GET.equals(m) || HttpMethod.HEAD.equals(m) || HttpMethod.OPTIONS.equals(m);
    }
}
