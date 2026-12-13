package sk.innovaite.orbit.accesstoken;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import sk.innovaite.orbit.config.OrbitDatabaseMigrator;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL store (table {@code access_token}, created by Flyway migration V1; expires_at nullable since V2).
 *
 * <p>The database enforces the invariants, so they hold across replicas without any in-memory
 * locking: unique hash, one name per user (case-insensitive), the per-user limit (counted under a
 * per-user advisory lock inside the inserting transaction) and ownership (every mutation filters
 * by {@code owner_sub}). While the database is not reachable or not yet migrated every call fails
 * with {@link AccessTokenException#storage} (HTTP 503) instead of blocking.
 */
@Slf4j
public final class JdbcAccessTokenStore implements AccessTokenStore {

    private static final String COLUMNS = "id, owner_sub, owner_username, name, token_hash, display_prefix, scopes, "
            + "owner_roles_snapshot, created_at, expires_at, last_used_at, rotated_at";
    private static final String UNAVAILABLE = "Access token store is unavailable";
    private static final String HASH_CONSTRAINT = "uq_access_token_hash";

    private static final RowMapper<AccessTokenRecord> MAPPER = (rs, i) -> AccessTokenRecord.builder()
            .id(rs.getObject("id", UUID.class).toString())
            .ownerSub(rs.getString("owner_sub"))
            .ownerUsername(rs.getString("owner_username"))
            .name(rs.getString("name"))
            .tokenHash(rs.getString("token_hash"))
            .displayPrefix(rs.getString("display_prefix"))
            .scopes(toList(rs.getArray("scopes")))
            .ownerRolesSnapshot(toList(rs.getArray("owner_roles_snapshot")))
            .createdAt(rs.getTimestamp("created_at").toInstant())
            .expiresAt(instant(rs.getTimestamp("expires_at")))
            .lastUsedAt(instant(rs.getTimestamp("last_used_at")))
            .rotatedAt(instant(rs.getTimestamp("rotated_at")))
            .build();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrbitDatabaseMigrator migrator;

    public JdbcAccessTokenStore(JdbcTemplate jdbc, OrbitDatabaseMigrator migrator) {
        this.jdbc = jdbc;
        this.migrator = migrator;
        DataSource dataSource = jdbc.getDataSource();
        if (dataSource == null) {
            throw new IllegalStateException("JdbcTemplate DataSource must not be null");
        }
        this.tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    @Override
    public boolean isPersistent() {
        return true;
    }

    @Override
    public boolean isAvailable() {
        return migrator.isReady();
    }

    @Override
    public InsertResult insert(AccessTokenRecord r, int maxPerUser) {
        return run(() -> {
            try {
                return tx.execute(status -> {
                    // Serialise concurrent creations of the same user (any replica) so the cap cannot be raced.
                    jdbc.query("SELECT pg_advisory_xact_lock(hashtext(?))", rs -> { }, r.getOwnerSub());
                    Integer count = jdbc.queryForObject("SELECT count(*) FROM access_token WHERE owner_sub = ?",
                            Integer.class, r.getOwnerSub());
                    if (count != null && count >= maxPerUser) {
                        return InsertResult.LIMIT_REACHED;
                    }
                    jdbc.update("INSERT INTO access_token (" + COLUMNS + ") "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            (PreparedStatement ps) -> {
                                ps.setObject(1, UUID.fromString(r.getId()));
                                ps.setString(2, r.getOwnerSub());
                                ps.setString(3, r.getOwnerUsername());
                                ps.setString(4, r.getName());
                                ps.setString(5, r.getTokenHash());
                                ps.setString(6, r.getDisplayPrefix());
                                ps.setArray(7, ps.getConnection().createArrayOf("text", r.getScopes().toArray()));
                                ps.setArray(8, ps.getConnection().createArrayOf("text",
                                        r.getOwnerRolesSnapshot().toArray()));
                                ps.setTimestamp(9, Timestamp.from(r.getCreatedAt()));
                                ps.setTimestamp(10, timestamp(r.getExpiresAt()));
                                ps.setTimestamp(11, timestamp(r.getLastUsedAt()));
                                ps.setTimestamp(12, timestamp(r.getRotatedAt()));
                            });
                    return InsertResult.CREATED;
                });
            } catch (DuplicateKeyException e) {
                String message = String.valueOf(e.getMessage());
                if (message.contains(HASH_CONSTRAINT)) {
                    // A 256-bit collision cannot happen in practice; fail loudly rather than reuse a secret.
                    throw new IllegalStateException("Token hash collision", e);
                }
                return InsertResult.NAME_TAKEN;
            }
        });
    }

    @Override
    public Optional<AccessTokenRecord> findByHash(String tokenHash) {
        return run(() -> jdbc.query("SELECT " + COLUMNS + " FROM access_token WHERE token_hash = ?", MAPPER, tokenHash)
                .stream().findFirst());
    }

    @Override
    public Optional<AccessTokenRecord> findByIdAndOwner(String id, String ownerSub) {
        UUID uuid = parse(id);
        if (uuid == null) {
            return Optional.empty();
        }
        return run(() -> jdbc.query("SELECT " + COLUMNS + " FROM access_token WHERE id = ? AND owner_sub = ?",
                MAPPER, uuid, ownerSub).stream().findFirst());
    }

    @Override
    public List<AccessTokenRecord> listByOwner(String ownerSub) {
        return run(() -> jdbc.query("SELECT " + COLUMNS + " FROM access_token WHERE owner_sub = ? "
                + "ORDER BY created_at DESC", MAPPER, ownerSub));
    }

    @Override
    public boolean updateSecret(AccessTokenRecord r) {
        UUID uuid = parse(r.getId());
        if (uuid == null) {
            return false;
        }
        return run(() -> jdbc.update("UPDATE access_token SET token_hash = ?, display_prefix = ?, scopes = ?, "
                + "owner_roles_snapshot = ?, expires_at = ?, rotated_at = ?, last_used_at = NULL "
                + "WHERE id = ? AND owner_sub = ?",
                (PreparedStatement ps) -> {
                    ps.setString(1, r.getTokenHash());
                    ps.setString(2, r.getDisplayPrefix());
                    ps.setArray(3, ps.getConnection().createArrayOf("text", r.getScopes().toArray()));
                    ps.setArray(4, ps.getConnection().createArrayOf("text", r.getOwnerRolesSnapshot().toArray()));
                    ps.setTimestamp(5, timestamp(r.getExpiresAt()));
                    ps.setTimestamp(6, timestamp(r.getRotatedAt()));
                    ps.setObject(7, uuid);
                    ps.setString(8, r.getOwnerSub());
                }) > 0);
    }

    @Override
    public boolean delete(String id, String ownerSub) {
        UUID uuid = parse(id);
        if (uuid == null) {
            return false;
        }
        return run(() -> jdbc.update("DELETE FROM access_token WHERE id = ? AND owner_sub = ?", uuid, ownerSub) > 0);
    }

    @Override
    public void touchLastUsed(String id, Instant usedAt, Instant notBefore) {
        UUID uuid = parse(id);
        if (uuid == null) {
            return;
        }
        try {
            jdbc.update("UPDATE access_token SET last_used_at = ? WHERE id = ? "
                    + "AND (last_used_at IS NULL OR last_used_at < ?)",
                    Timestamp.from(usedAt), uuid, Timestamp.from(notBefore));
        } catch (DataAccessException e) {
            // Best effort: never fail an authenticated request because of a usage timestamp.
            log.warn("Could not update lastUsedAt of token {}: {}", id, e.getClass().getSimpleName());
        }
    }

    @Override
    public int purgeExpired(Instant expiredBefore) {
        return run(() -> jdbc.update("DELETE FROM access_token WHERE expires_at IS NOT NULL AND expires_at < ?", Timestamp.from(expiredBefore)));
    }

    // ── helpers ────────────────────────────────────────────────────────────────

    private <T> T run(java.util.function.Supplier<T> action) {
        if (!migrator.isReady()) {
            throw AccessTokenException.storage(UNAVAILABLE, null);
        }
        try {
            return action.get();
        } catch (DataAccessException e) {
            // Class name only: the message can contain SQL and connection details.
            log.error("Access token store failure: {}", e.getClass().getSimpleName());
            throw AccessTokenException.storage(UNAVAILABLE, e);
        }
    }

    private static UUID parse(String id) {
        try {
            return UUID.fromString(id);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static List<String> toList(Array array) throws SQLException {
        if (array == null) {
            return new java.util.ArrayList<>();
        }
        Object[] values = (Object[]) array.getArray();
        List<String> result = new java.util.ArrayList<>(values.length);
        for (Object value : values) {
            result.add(String.valueOf(value));
        }
        return result;
    }
}
