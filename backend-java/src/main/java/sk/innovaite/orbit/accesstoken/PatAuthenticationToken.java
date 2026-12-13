package sk.innovaite.orbit.accesstoken;

import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

import java.util.Collection;
import java.util.Set;

/**
 * Authentication produced by a valid personal access token. Carries only {@code SCOPE_*}
 * authorities; it never carries realm roles.
 */
public class PatAuthenticationToken extends AbstractAuthenticationToken {

    private static final long serialVersionUID = 1L;

    private final PatPrincipal principal;
    private final Set<AccessTokenScope> scopes;

    /** Identity behind an authenticated token. */
    public record PatPrincipal(String tokenId, String ownerSub, String ownerUsername) implements java.io.Serializable { }

    public PatAuthenticationToken(PatPrincipal principal, Set<AccessTokenScope> scopes) {
        super(toAuthorities(scopes));
        this.principal = principal;
        this.scopes = Set.copyOf(scopes);
        setAuthenticated(true);
    }

    private static Collection<GrantedAuthority> toAuthorities(Set<AccessTokenScope> scopes) {
        return scopes.stream()
                .map(s -> (GrantedAuthority) new SimpleGrantedAuthority(s.authority()))
                .toList();
    }

    public Set<AccessTokenScope> getScopes() {
        return scopes;
    }

    @Override
    public Object getCredentials() {
        return "";
    }

    @Override
    public Object getPrincipal() {
        return principal;
    }

    @Override
    public String getName() {
        return principal.ownerUsername() != null ? principal.ownerUsername() : principal.ownerSub();
    }
}
