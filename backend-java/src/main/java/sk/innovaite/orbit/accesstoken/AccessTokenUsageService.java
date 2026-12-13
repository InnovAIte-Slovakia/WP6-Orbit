package sk.innovaite.orbit.accesstoken;

import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

/**
 * Durable PAT usage journal: one row per request carrying a PAT, retained for
 * {@code orbit.access-tokens.usage-audit.retention-days}.
 *
 * <p>Writes happen on the request path and are fail-open: any failure is logged as a WARN (exception
 * class name only, messages can carry SQL or connection details) and never reaches the caller.
 */
@Slf4j
public class AccessTokenUsageService {

    private final AccessTokenUsageStore store;
    private final AccessTokenProperties props;
    private final Clock clock;

    public AccessTokenUsageService(AccessTokenUsageStore store, AccessTokenProperties props, Clock clock) {
        this.store = store;
        this.props = props;
        this.clock = clock;
    }

    /** A service that journals nothing. */
    public static AccessTokenUsageService disabled() {
        return new AccessTokenUsageService(new NoopAccessTokenUsageStore(), new AccessTokenProperties(), Clock.systemUTC());
    }

    /** Journal a request of a valid token with its final status. */
    public void recordAuthenticated(AccessTokenRecord token, String method, String path, int httpStatus) {
        append(new AccessTokenUsageStore.Entry(token.getId(), token.getOwnerSub(), null, method, path, httpStatus,
                clock.instant()));
    }

    /** Journal a request with an unknown, rotated, expired or deleted token (401). */
    public void recordDenied(String displayPrefix, String method, String path) {
        append(new AccessTokenUsageStore.Entry(null, null, displayPrefix, method, path, 401, clock.instant()));
    }

    private void append(AccessTokenUsageStore.Entry entry) {
        if (!store.isActive()) {
            return;
        }
        try {
            store.append(entry);
        } catch (RuntimeException e) {
            log.warn("access_token.usage_journal_write_failed: {}", e.getClass().getSimpleName());
        }
    }

    /** Remove rows strictly older than the retention. Safe on several replicas. */
    @Scheduled(cron = "0 37 3 * * *")
    public void purge() {
        if (!store.isActive()) {
            return;
        }
        Instant threshold = clock.instant().minus(Math.max(1, props.getUsageAudit().getRetentionDays()), ChronoUnit.DAYS);
        try {
            int removed = store.purgeOlderThan(threshold);
            if (removed > 0) {
                log.info("access_token.usage_purged count={}", removed);
            }
        } catch (RuntimeException e) {
            log.warn("Skipping access token usage purge: {}", e.getClass().getSimpleName());
        }
    }
}
