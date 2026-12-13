package sk.innovaite.orbit.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Orbit's own PostgreSQL database ({@code db.*}). Not the read-only LLM logs database
 * ({@code db-orbit-logs.*}). The schema is managed by Flyway.
 *
 * <p>The database is optional: with {@code db.enabled=false} (default) nothing connects and features
 * that need it (access tokens) fall back to an in-memory store.
 */
@Data
@ConfigurationProperties(prefix = "db")
public class OrbitDbProperties {

    /** Master switch: connect, run Flyway migrations and store access tokens in PostgreSQL. */
    private boolean enabled;

    private String host = "";
    private int port = 5432;
    private String name = "orbit";
    /** Schema owned by Orbit inside the database; Flyway creates it and keeps its history there. */
    private String schema = "orbit";
    /** Let Flyway run CREATE SCHEMA; set false when an operator creates the schema. */
    private boolean createSchema = true;
    /** Secret, delivered by environment variable only. */
    private String username = "";
    /** Secret, delivered by environment variable only. */
    private String password = "";
    private int poolSize = 10;
    private String sslMode = "disable";
    /** Connection attempt timeout. */
    private long connectionTimeoutMs = 3000;
    /** Delay between migration retries while the database is unreachable or not yet migrated. */
    private long migrateRetryMs = 60_000;
}
