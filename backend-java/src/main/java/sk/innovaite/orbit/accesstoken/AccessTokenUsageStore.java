package sk.innovaite.orbit.accesstoken;

import java.time.Instant;

/**
 * Append-only store of the PAT usage journal ({@code access_token_usage}). Only the PostgreSQL
 * implementation persists anything; without a database the journal is a no-op.
 */
public interface AccessTokenUsageStore {

    /**
     * One journal row.
     *
     * @param tokenId       id of the authenticated token, null for a denied token
     * @param ownerSub      owner of the token, null for a denied token
     * @param displayPrefix presented token prefix, only for a denied token
     */
    record Entry(String tokenId, String ownerSub, String displayPrefix, String method, String path,
                 int httpStatus, Instant timestamp) { }

    /** False when nothing is ever written (in-memory mode or the journal is switched off). */
    boolean isActive();

    /** Append one row. Throws a runtime exception on failure; callers treat that as fail-open. */
    void append(Entry entry);

    /** Delete rows strictly older than the threshold; returns the number of deleted rows. */
    int purgeOlderThan(Instant threshold);
}
