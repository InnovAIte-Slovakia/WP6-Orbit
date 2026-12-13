package sk.innovaite.orbit.accesstoken;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence abstraction for access token records. Implementations must be thread-safe and
 * enforce the invariants themselves (unique hash, unique name per user, per-user limit, ownership),
 * because several application replicas share one store.
 *
 * <p>Infrastructure failures are reported as {@link AccessTokenException#storage}, which maps to 503.
 */
public interface AccessTokenStore {

    /** Outcome of {@link #insert}. */
    enum InsertResult { CREATED, LIMIT_REACHED, NAME_TAKEN }

    /** False when records only live in memory and are lost on restart. */
    boolean isPersistent();

    /** False while the backing database is unreachable or not yet migrated. */
    boolean isAvailable();

    /** Insert unless the owner already holds {@code maxPerUser} tokens or already has that name. */
    InsertResult insert(AccessTokenRecord record, int maxPerUser);

    Optional<AccessTokenRecord> findByHash(String tokenHash);

    Optional<AccessTokenRecord> findByIdAndOwner(String id, String ownerSub);

    List<AccessTokenRecord> listByOwner(String ownerSub);

    /**
     * Replace the secret of a token (rotation): hash, prefix, scopes, roles snapshot, expiry and
     * rotation time are updated, {@code lastUsedAt} is reset.
     *
     * @return false when no such token exists for that owner
     */
    boolean updateSecret(AccessTokenRecord record);

    /** @return false when no such token exists for that owner */
    boolean delete(String id, String ownerSub);

    /** Set {@code lastUsedAt} unless it is already at or after {@code notBefore} (throttle). Best effort. */
    void touchLastUsed(String id, Instant usedAt, Instant notBefore);

    /** Delete tokens that expired before the given instant; returns how many. */
    int purgeExpired(Instant expiredBefore);
}
