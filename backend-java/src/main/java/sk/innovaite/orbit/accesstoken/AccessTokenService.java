package sk.innovaite.orbit.accesstoken;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;

/**
 * Creates, rotates, deletes and authenticates personal access tokens.
 *
 * <p>Only the SHA-256 hash of a token is stored. Tokens are 256-bit random values, so a plain hash
 * is sufficient. The service holds no state: every check goes to the {@link AccessTokenStore}, which
 * enforces uniqueness, the per-user limit and ownership itself, so a revocation is effective at once
 * on every replica.
 */
@Slf4j
public class AccessTokenService {

    /** Fixed token prefix; lets the backend and secret scanners recognise a token. */
    public static final String TOKEN_PREFIX = "orbpat_";

    /** Realm role that allows management scopes. */
    public static final String MANAGEMENT_ROLE = "orbitManagement";

    private static final int TOKEN_BYTES = 32;
    private static final int DISPLAY_PREFIX_LENGTH = 11;
    private static final int MIN_NAME_LENGTH = 3;
    private static final int MAX_NAME_LENGTH = 60;
    private static final int EXPIRING_SOON_DAYS = 7;

    private final AccessTokenStore store;
    private final AccessTokenProperties props;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    public AccessTokenService(AccessTokenStore store, AccessTokenProperties props, Clock clock) {
        this.store = store;
        this.props = props;
        this.clock = clock;
        if (!store.isPersistent()) {
            log.warn("Access tokens are stored in memory only and will be lost on restart (db.enabled=false)");
        }
    }

    /** A freshly issued token: metadata plus the one-time plaintext value. */
    public record IssuedToken(AccessTokenRecord record, String token) { }

    /** Token status shown in the UI. */
    public enum Status { ACTIVE, EXPIRING, EXPIRED }

    // ── Queries ────────────────────────────────────────────────────────────────

    public boolean isPersistent() {
        return store.isPersistent();
    }

    /** False while the database is down or not yet migrated; the API answers 503 then. */
    public boolean isAvailable() {
        return store.isAvailable();
    }

    public AccessTokenProperties getProperties() {
        return props;
    }

    /** Scopes a user holding the given roles may put on a token. */
    public Set<AccessTokenScope> allowedScopes(Collection<String> roles) {
        if (roles != null && roles.contains(MANAGEMENT_ROLE)) {
            return EnumSet.allOf(AccessTokenScope.class);
        }
        return EnumSet.noneOf(AccessTokenScope.class);
    }

    public List<AccessTokenRecord> list(String ownerSub) {
        return store.listByOwner(ownerSub);
    }

    public Status statusOf(AccessTokenRecord record) {
        Instant now = clock.instant();
        if (record.getExpiresAt() == null) {
            return Status.ACTIVE; // valid until revoked
        }
        if (!record.getExpiresAt().isAfter(now)) {
            return Status.EXPIRED;
        }
        if (record.getExpiresAt().isBefore(now.plus(EXPIRING_SOON_DAYS, ChronoUnit.DAYS))) {
            return Status.EXPIRING;
        }
        return Status.ACTIVE;
    }

    // ── Commands ───────────────────────────────────────────────────────────────

    public IssuedToken create(String ownerSub, String ownerUsername, Collection<String> ownerRoles,
                              String name, Collection<String> requestedScopes, Integer expiresInDays) {
        return create(ownerSub, ownerUsername, ownerRoles, name, requestedScopes, expiresInDays, null);
    }

    /**
     * @param unlimited {@code true} for a token valid until revoked (stored with a NULL expiry); mutually
     *                  exclusive with {@code expiresInDays}
     */
    public IssuedToken create(String ownerSub, String ownerUsername, Collection<String> ownerRoles,
                              String name, Collection<String> requestedScopes, Integer expiresInDays,
                              Boolean unlimited) {
        String cleanName = validateName(name);
        Set<String> scopes = validateScopes(requestedScopes, ownerRoles);
        boolean never = isUnlimited(unlimited, expiresInDays);
        int days = never ? 0 : validateLifetime(expiresInDays);

        Instant now = clock.instant();
        String token = generateToken();
        AccessTokenRecord record = AccessTokenRecord.builder()
                .id(UUID.randomUUID().toString())
                .name(cleanName)
                .ownerSub(ownerSub)
                .ownerUsername(ownerUsername)
                .tokenHash(hash(token))
                .displayPrefix(token.substring(0, DISPLAY_PREFIX_LENGTH))
                .scopes(new ArrayList<>(scopes))
                .ownerRolesSnapshot(ownerRoles == null ? new ArrayList<>() : new ArrayList<>(ownerRoles))
                .createdAt(now)
                .expiresAt(never ? null : now.plus(days, ChronoUnit.DAYS))
                .build();
        switch (store.insert(record, props.getMaxPerUser())) {
            case LIMIT_REACHED -> throw AccessTokenException.conflict(
                    "Token limit reached (" + props.getMaxPerUser() + " per user)");
            case NAME_TAKEN -> throw AccessTokenException.conflict(
                    "You already have a token named '" + cleanName + "'");
            default -> { }
        }
        log.info("access_token.created userId={} tokenId={} scopes={} expiresAt={}",
                ownerSub, record.getId(), record.getScopes(), record.getExpiresAt());
        return new IssuedToken(record, token);
    }

    /**
     * Replace the secret of an existing token. The old secret stops working immediately. Scopes the
     * owner no longer may hold (by current roles) are dropped.
     *
     * <p>Lifetime: {@code unlimited=true} clears the expiry; an explicit {@code expiresInDays} re-dates the
     * token from now; with neither, the stored expiry is kept (a never-expiring token stays so).
     */
    public IssuedToken rotate(String ownerSub, Collection<String> ownerRoles, String id, Integer expiresInDays) {
        return rotate(ownerSub, ownerRoles, id, expiresInDays, null);
    }

    public IssuedToken rotate(String ownerSub, Collection<String> ownerRoles, String id, Integer expiresInDays,
                              Boolean unlimited) {
        boolean never = isUnlimited(unlimited, expiresInDays);
        Integer days = never || expiresInDays == null ? null : validateLifetime(expiresInDays);
        AccessTokenRecord existing = store.findByIdAndOwner(id, ownerSub).orElseThrow(AccessTokenException::notFound);
        Set<AccessTokenScope> allowed = allowedScopes(ownerRoles);
        List<String> scopes = existing.getScopes().stream()
                .filter(s -> AccessTokenScope.fromValue(s).map(allowed::contains).orElse(false))
                .collect(Collectors.toCollection(ArrayList::new));

        Instant now = clock.instant();
        String token = generateToken();
        AccessTokenRecord rotated = existing.toBuilder()
                .tokenHash(hash(token))
                .displayPrefix(token.substring(0, DISPLAY_PREFIX_LENGTH))
                .scopes(scopes)
                .ownerRolesSnapshot(ownerRoles == null ? new ArrayList<>() : new ArrayList<>(ownerRoles))
                .expiresAt(never ? null : days != null ? now.plus(days, ChronoUnit.DAYS) : existing.getExpiresAt())
                .rotatedAt(now)
                .lastUsedAt(null)
                .build();
        if (!store.updateSecret(rotated)) {
            throw AccessTokenException.notFound();
        }
        log.info("access_token.rotated userId={} tokenId={} scopes={} expiresAt={}",
                ownerSub, id, rotated.getScopes(), rotated.getExpiresAt());
        return new IssuedToken(rotated, token);
    }

    public void delete(String ownerSub, String id) {
        if (!store.delete(id, ownerSub)) {
            throw AccessTokenException.notFound();
        }
        log.info("access_token.deleted userId={} tokenId={}", ownerSub, id);
    }

    // ── Authentication ─────────────────────────────────────────────────────────

    /** True when the string looks like one of our tokens (prefix check only). */
    public static boolean isToken(String bearerValue) {
        return bearerValue != null && bearerValue.startsWith(TOKEN_PREFIX);
    }

    /**
     * Resolve a presented token to its record, or empty when unknown or expired.
     *
     * @throws AccessTokenException (503) when the store is unavailable, so callers can tell
     *         "try again later" apart from "this token is invalid"
     */
    public Optional<AccessTokenRecord> authenticate(String token) {
        if (!isToken(token)) {
            return Optional.empty();
        }
        Optional<AccessTokenRecord> found = store.findByHash(hash(token));
        if (found.isEmpty()) {
            return Optional.empty();
        }
        AccessTokenRecord record = found.get();
        // Constant-time compare of the hashes, even though the lookup was by hash.
        if (!MessageDigest.isEqual(hash(token).getBytes(StandardCharsets.UTF_8),
                record.getTokenHash().getBytes(StandardCharsets.UTF_8))) {
            return Optional.empty();
        }
        Instant now = clock.instant();
        if (record.getExpiresAt() != null && !record.getExpiresAt().isAfter(now)) {
            return Optional.empty();
        }
        store.touchLastUsed(record.getId(), now, now.minus(props.getLastUsedFlushInterval()));
        return Optional.of(record);
    }

    // ── Maintenance ────────────────────────────────────────────────────────────

    /** Remove tokens that expired more than {@code purgeAfterExpiryDays} ago. Safe on several replicas. */
    @Scheduled(cron = "0 17 3 * * *")
    public void purgeExpired() {
        Instant threshold = clock.instant().minus(props.getPurgeAfterExpiryDays(), ChronoUnit.DAYS);
        try {
            int removed = store.purgeExpired(threshold);
            if (removed > 0) {
                log.info("access_token.purged count={}", removed);
            }
        } catch (AccessTokenException e) {
            log.warn("Skipping access token purge: {}", e.getMessage());
        }
    }

    // ── Validation ─────────────────────────────────────────────────────────────

    private String validateName(String name) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.length() < MIN_NAME_LENGTH || trimmed.length() > MAX_NAME_LENGTH) {
            throw AccessTokenException.invalid(
                    "Name must be " + MIN_NAME_LENGTH + " to " + MAX_NAME_LENGTH + " characters");
        }
        return trimmed;
    }

    private Set<String> validateScopes(Collection<String> requested, Collection<String> ownerRoles) {
        Set<AccessTokenScope> allowed = allowedScopes(ownerRoles);
        Set<String> result = new LinkedHashSet<>();
        for (String value : requested == null ? List.<String>of() : requested) {
            AccessTokenScope scope = AccessTokenScope.fromValue(value)
                    .orElseThrow(() -> AccessTokenException.invalid("Unknown scope"));
            if (!allowed.contains(scope)) {
                throw new AccessTokenException(HttpStatus.FORBIDDEN,
                        "Scope '" + scope.getValue() + "' is not allowed for your account");
            }
            result.add(scope.getValue());
        }
        return result;
    }

    /** Resolves the "never until revoked" request flag; rejects contradictory or disabled use. */
    private boolean isUnlimited(Boolean unlimited, Integer expiresInDays) {
        if (!Boolean.TRUE.equals(unlimited)) {
            return false;
        }
        if (expiresInDays != null) {
            throw AccessTokenException.invalid("'unlimited' and 'expiresInDays' are mutually exclusive");
        }
        if (!props.isUnlimitedLifetimeAllowed()) {
            throw AccessTokenException.invalid("Tokens without an expiry are not allowed");
        }
        return true;
    }

    private int validateLifetime(Integer days) {
        if (days == null || days < 1 || days > props.getMaxLifetimeDays()) {
            throw AccessTokenException.invalid(
                    "Lifetime must be between 1 and " + props.getMaxLifetimeDays() + " days");
        }
        return days;
    }

    private String generateToken() {
        byte[] bytes = new byte[TOKEN_BYTES];
        random.nextBytes(bytes);
        return TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String hash(String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** Collect scope strings as enum set; helper for authorization code. */
    public static Set<AccessTokenScope> parseScopes(Collection<String> values) {
        return values.stream()
                .map(AccessTokenScope::fromValue)
                .flatMap(Optional::stream)
                .collect(Collectors.toCollection(() -> EnumSet.noneOf(AccessTokenScope.class)));
    }
}
