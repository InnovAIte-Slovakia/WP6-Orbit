package sk.innovaite.orbit.accesstoken;

import org.springframework.security.oauth2.jwt.Jwt;

import java.util.List;
import java.util.Map;

/**
 * The logged-in Keycloak user, resolved from the JWT.
 *
 * @param sub      stable Keycloak user id
 * @param username preferred_username claim (falls back to sub)
 * @param roles    realm roles
 */
public record CurrentUser(String sub, String username, List<String> roles) {

    public static CurrentUser from(Jwt jwt) {
        String username = jwt.getClaimAsString("preferred_username");
        List<String> roles = List.of();
        Map<String, Object> realmAccess = jwt.getClaimAsMap("realm_access");
        if (realmAccess != null && realmAccess.get("roles") instanceof List<?> list) {
            roles = list.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        }
        return new CurrentUser(jwt.getSubject(), username != null ? username : jwt.getSubject(), roles);
    }
}
