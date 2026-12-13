package sk.innovaite.orbit.accesstoken;

import java.util.Arrays;
import java.util.Optional;

/**
 * Scopes a personal access token can carry. Scopes only ever narrow what the owner's
 * Keycloak roles already allow; they never grant more.
 */
public enum AccessTokenScope {

    /** Access to interactive LLM, search and app-log endpoints. Implied by both management scopes. */
    VIEW_READ("view:read", "Use interactive LLM prompts, incident/output search and app-log queries"),

    /** Read-only (GET/HEAD/OPTIONS) access to the management endpoints. */
    MANAGE_READ("manage:read", "Read agent, config and monitoring settings"),

    /** Full access (all HTTP methods) to the management endpoints. Implies {@link #MANAGE_READ}. */
    MANAGE_WRITE("manage:write", "Create, change and delete agents, config and monitoring settings");

    private final String value;
    private final String description;

    AccessTokenScope(String value, String description) {
        this.value = value;
        this.description = description;
    }

    public String getValue() {
        return value;
    }

    public String getDescription() {
        return description;
    }

    /** Spring Security authority string carried by an authenticated PAT. */
    public String authority() {
        return "SCOPE_" + value;
    }

    public static Optional<AccessTokenScope> fromValue(String value) {
        return Arrays.stream(values()).filter(s -> s.value.equals(value)).findFirst();
    }
}
