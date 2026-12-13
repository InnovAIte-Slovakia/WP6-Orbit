package sk.innovaite.orbit.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.springframework.scheduling.annotation.Scheduled;

import javax.sql.DataSource;

/**
 * Runs Flyway against the Orbit database. Never throws: when the database is unreachable or the
 * migration fails, the application keeps running (monitoring and agents do not need this database)
 * and the migration is retried until it succeeds. Features that need the database must check
 * {@link #isReady()}.
 *
 * <p>Flyway takes a PostgreSQL advisory lock, so replicas that start together migrate only once.
 * {@code orbit_logs} is never touched.
 */
@Slf4j
public class OrbitDatabaseMigrator {

    private final DataSource dataSource;
    private final OrbitDbProperties props;
    private volatile boolean ready;
    private volatile String version = "none";

    public OrbitDatabaseMigrator(DataSource dataSource, OrbitDbProperties props) {
        this.dataSource = dataSource;
        this.props = props;
    }

    @PostConstruct
    public void init() {
        migrate();
    }

    /** Retry while not ready; a no-op afterwards. */
    @Scheduled(fixedDelayString = "${db.migrate-retry-ms:60000}", initialDelayString = "${db.migrate-retry-ms:60000}")
    public void retryUntilReady() {
        if (!ready) {
            migrate();
        }
    }

    /** True once the schema is migrated to the latest version known to this build. */
    public boolean isReady() {
        return ready;
    }

    public String getVersion() {
        return version;
    }

    /** Attempt a migration now. */
    public synchronized boolean migrate() {
        try {
            Flyway flyway = Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .schemas(props.getSchema())
                    .defaultSchema(props.getSchema())
                    .createSchemas(props.isCreateSchema())
                    .validateOnMigrate(true)
                    .cleanDisabled(true)
                    .baselineOnMigrate(false)
                    .load();
            int applied = flyway.migrate().migrationsExecuted;
            MigrationInfo current = flyway.info().current();
            version = current != null ? current.getVersion().getVersion() : "none";
            ready = true;
            log.info("Orbit database ready: schema={} version={} migrationsApplied={}", props.getSchema(), version, applied);
        } catch (Exception e) {
            ready = false;
            // Message only: never the connection details or credentials.
            log.warn("Orbit database not available, retrying in {} ms: {}: {}", props.getMigrateRetryMs(),
                    e.getClass().getSimpleName(), rootMessage(e));
        }
        return ready;
    }

    private static String rootMessage(Throwable t) {
        Throwable root = t;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return message == null ? root.getClass().getSimpleName() : message.lines().findFirst().orElse("");
    }
}
