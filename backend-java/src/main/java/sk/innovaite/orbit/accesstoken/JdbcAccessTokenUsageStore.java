package sk.innovaite.orbit.accesstoken;

import org.springframework.jdbc.core.JdbcTemplate;
import sk.innovaite.orbit.config.OrbitDatabaseMigrator;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

/**
 * PostgreSQL journal store (table {@code access_token_usage}, Flyway migration V3). The table has no
 * foreign key to {@code access_token}: rotating or deleting a token keeps its rows.
 */
public class JdbcAccessTokenUsageStore implements AccessTokenUsageStore {

    private final JdbcTemplate jdbc;
    private final OrbitDatabaseMigrator migrator;

    public JdbcAccessTokenUsageStore(JdbcTemplate jdbc, OrbitDatabaseMigrator migrator) {
        this.jdbc = jdbc;
        this.migrator = migrator;
    }

    @Override
    public boolean isActive() {
        return true;
    }

    @Override
    public void append(Entry e) {
        if (!migrator.isReady()) {
            // Fail fast instead of waiting for a connection timeout on the request path.
            throw new IllegalStateException("Orbit database is not ready");
        }
        UUID tokenId = e.tokenId() == null ? null : UUID.fromString(e.tokenId());
        jdbc.update("INSERT INTO access_token_usage (token_id, owner_sub, display_prefix, method, path, http_status, ts) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                tokenId, e.ownerSub(), e.displayPrefix(), e.method(), e.path(), e.httpStatus(), Timestamp.from(e.timestamp()));
    }

    @Override
    public int purgeOlderThan(Instant threshold) {
        if (!migrator.isReady()) {
            throw new IllegalStateException("Orbit database is not ready");
        }
        return jdbc.update("DELETE FROM access_token_usage WHERE ts < ?", Timestamp.from(threshold));
    }
}
