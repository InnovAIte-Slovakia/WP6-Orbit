package sk.innovaite.orbit.service;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Background health checker for the LiteLLM PostgreSQL data source ({@code orbit_logs} DB).
 *
 * <p>Performs a lightweight {@code SELECT 1} ping every
 * {@code db-orbit-logs.health.check-interval-ms} milliseconds (default 30 s).
 * The result is stored in an {@link AtomicReference} so callers can read the latest
 * status without any blocking — mirroring the pattern used by {@link LlmService}.
 *
 * <p>Connectivity failures (timeout, host unreachable, authentication) produce
 * {@code DOWN} status with a descriptive error message. An initial check is run
 * at startup in a daemon thread so the first {@code GET /api/status} response is
 * meaningful rather than always returning {@code PENDING}.
 */
@Slf4j
@Service
public class LlmLogDbHealthService {

    // ── Status types ──────────────────────────────────────────────────────────

    public enum DbStatus {
        PENDING, UP, DOWN
    }

    /**
     * Immutable snapshot of the data-source health at a particular instant.
     *
     * @param status       current connectivity state
     * @param checkedAt    when this snapshot was taken ({@code null} when PENDING)
     * @param errorMessage human-readable error detail; {@code null} when UP
     */
    public record DbHealthStatus(DbStatus status, Instant checkedAt, String errorMessage) {

        /** Convenience factory for a PENDING initial state. */
        public static DbHealthStatus pending() {
            return new DbHealthStatus(DbStatus.PENDING, null, null);
        }

        /** Convenience factory for a successful ping. */
        public static DbHealthStatus up() {
            return new DbHealthStatus(DbStatus.UP, Instant.now(), null);
        }

        /** Convenience factory for a failed ping. */
        public static DbHealthStatus down(String error) {
            return new DbHealthStatus(DbStatus.DOWN, Instant.now(), error);
        }
    }

    // ── State ─────────────────────────────────────────────────────────────────

    private final AtomicReference<DbHealthStatus> healthStatus =
            new AtomicReference<>(DbHealthStatus.pending());

    private final DataSource orbitLogsDataSource;

    // ── Constructor ───────────────────────────────────────────────────────────

    public LlmLogDbHealthService(
            @Qualifier("orbitLogsDataSource") DataSource orbitLogsDataSource) {
        this.orbitLogsDataSource = orbitLogsDataSource;
    }

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    /**
     * Run an initial health check in a background daemon thread immediately after
     * the bean is constructed, so the very first {@code GET /api/status} call has
     * a real result rather than {@code PENDING}.
     */
    @PostConstruct
    public void triggerInitialHealthCheck() {
        Thread t = new Thread(this::ping, "litellm-db-health-init");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Periodic health check — runs every {@code db-orbit-logs.health.check-interval-ms}
     * milliseconds (default: 30 000 ms, same cadence as LLM model health checks).
     */
    @Scheduled(fixedDelayString = "${db-orbit-logs.health.check-interval-ms:30000}")
    public void scheduledHealthCheck() {
        ping();
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Returns the most recent health snapshot. Never blocks — always returns the
     * last cached result (which may be {@code PENDING} immediately after startup).
     */
    public DbHealthStatus getStatus() {
        return healthStatus.get();
    }

    // ── Internal ─────────────────────────────────────────────────────────────

    /**
     * Execute a {@code SELECT 1} against the orbit-logs PostgreSQL instance and
     * update {@link #healthStatus} with the outcome.
     *
     * <p>The JDBC connection socket timeout is controlled by the driver-level
     * {@code socketTimeout} parameter on the JDBC URL. The connect timeout relies
     * on the OS TCP stack; a failed connection typically surfaces within a few
     * seconds when the host is unreachable.
     */
    private void ping() {
        try (Connection conn = orbitLogsDataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 1")) {
            ps.setQueryTimeout(5);   // seconds — guards against slow-query hangs
            ps.execute();
            DbHealthStatus prev = healthStatus.get();
            healthStatus.set(DbHealthStatus.up());
            if (prev.status() != DbStatus.UP) {
                log.info("LiteLLM PostgreSQL data source is UP");
            } else {
                log.debug("LiteLLM PostgreSQL data source ping OK");
            }
        } catch (Exception e) {
            String msg = buildErrorMessage(e);
            DbHealthStatus prev = healthStatus.get();
            healthStatus.set(DbHealthStatus.down(msg));
            if (prev.status() != DbStatus.DOWN) {
                log.warn("LiteLLM PostgreSQL data source is DOWN: {}", msg);
            } else {
                log.debug("LiteLLM PostgreSQL data source still DOWN: {}", msg);
            }
        }
    }

    /**
     * Build a concise human-readable error message from the caught exception.
     * Connectivity errors are reported directly; for other SQL exceptions only
     * the first sentence of the PostgreSQL message is used to avoid noise.
     */
    private static String buildErrorMessage(Exception e) {
        Throwable root = rootCause(e);
        String raw = root.getMessage();
        if (raw == null || raw.isBlank()) {
            return root.getClass().getSimpleName();
        }
        // Keep only the first line / sentence to avoid multi-line PG error dumps
        int nl = raw.indexOf('\n');
        return nl > 0 ? raw.substring(0, nl).trim() : raw.trim();
    }

    /** Walk the cause chain to reach the most specific cause. */
    private static Throwable rootCause(Throwable t) {
        Throwable cause;
        while ((cause = t.getCause()) != null) {
            t = cause;
        }
        return t;
    }
}
