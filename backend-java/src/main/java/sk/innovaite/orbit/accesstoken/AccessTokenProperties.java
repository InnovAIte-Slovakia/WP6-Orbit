package sk.innovaite.orbit.accesstoken;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * Configuration for personal access tokens ({@code orbit.access-tokens.*}).
 */
@Data
@ConfigurationProperties(prefix = "orbit.access-tokens")
public class AccessTokenProperties {

    /** Master switch. The feature is additionally inactive when Keycloak is not configured. */
    private boolean enabled = true;

    /** Hard upper bound for a dated token lifetime. */
    private int maxLifetimeDays = 365;

    /** Lifetime pre-selected in the UI. */
    private int defaultLifetimeDays = 30;

    /** Whether tokens that are valid until revoked (no expiry) may be created or rotated into. */
    private boolean unlimitedLifetimeAllowed = true;

    /** Maximum number of tokens a single user may hold. */
    private int maxPerUser = 20;

    /** Minimum interval between persisted {@code lastUsedAt} updates of one token. */
    private Duration lastUsedFlushInterval = Duration.ofMinutes(10);

    /** Expired tokens are physically removed this long after they expired. */
    private int purgeAfterExpiryDays = 30;

    /** Durable usage journal of PAT requests (requires the PostgreSQL store). */
    private UsageAudit usageAudit = new UsageAudit();

    /** {@code orbit.access-tokens.usage-audit.*} */
    @Data
    public static class UsageAudit {

        /** Master switch: when false nothing is written and nothing is purged. */
        private boolean enabled = true;

        /** Journal rows older than this many days are deleted by the daily purge. */
        private int retentionDays = 90;
    }
}
