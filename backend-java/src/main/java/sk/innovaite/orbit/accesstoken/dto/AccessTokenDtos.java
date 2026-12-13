package sk.innovaite.orbit.accesstoken.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/**
 * Request and response shapes of the access token API.
 */
public final class AccessTokenDtos {

    private AccessTokenDtos() {
    }

    public record CreateRequest(
            @NotBlank @Size(min = 3, max = 60) String name,
            List<String> scopes,
            Integer expiresInDays,
            Boolean unlimited) { }

    /** Both fields absent: keep the stored expiry. */
    public record RotateRequest(Integer expiresInDays, Boolean unlimited) { }

    /** Token metadata; never contains the secret. */
    public record TokenView(
            String id,
            String name,
            String displayPrefix,
            List<String> scopes,
            Instant createdAt,
            Instant expiresAt, // null = valid until revoked
            Instant lastUsedAt,
            Instant rotatedAt,
            String status) { }

    /** Metadata plus the one-time plaintext token. */
    public record IssuedTokenView(TokenView token, String value) { }

    public record ScopeOption(String value, String description) { }

    public record Options(
            int maxLifetimeDays,
            int defaultLifetimeDays,
            int maxPerUser,
            boolean unlimitedLifetimeAllowed,
            boolean persistent,
            boolean available,
            List<ScopeOption> allowedScopes) { }
}
