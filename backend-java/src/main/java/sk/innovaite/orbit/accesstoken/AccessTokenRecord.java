package sk.innovaite.orbit.accesstoken;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Persisted representation of a personal access token. The token itself is never stored,
 * only its SHA-256 hash.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class AccessTokenRecord {

    private String id;
    private String name;
    private String ownerSub;
    private String ownerUsername;
    /** Hex SHA-256 of the full token. */
    private String tokenHash;
    /** First characters of the token, safe to display. */
    private String displayPrefix;
    @Builder.Default
    private List<String> scopes = new ArrayList<>();
    @Builder.Default
    private List<String> ownerRolesSnapshot = new ArrayList<>();
    private Instant createdAt;
    private Instant expiresAt;
    private volatile Instant lastUsedAt;
    private Instant rotatedAt;
}
