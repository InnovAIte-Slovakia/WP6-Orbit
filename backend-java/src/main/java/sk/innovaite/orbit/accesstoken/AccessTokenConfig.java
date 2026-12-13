package sk.innovaite.orbit.accesstoken;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import sk.innovaite.orbit.config.OrbitDatabaseMigrator;

import java.time.Clock;

/**
 * Wiring of the access token feature. Tokens live in the Orbit PostgreSQL database when
 * {@code db.enabled=true}, otherwise in memory (lost on restart).
 */
@Slf4j
@Configuration
@ConditionalOnProperty(prefix = "orbit.access-tokens", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AccessTokenConfig {

    @Bean
    @ConditionalOnProperty(prefix = "db", name = "enabled", havingValue = "true")
    public AccessTokenStore jdbcAccessTokenStore(@Qualifier("orbitJdbcTemplate") JdbcTemplate orbitJdbcTemplate,
                                                 OrbitDatabaseMigrator migrator) {
        log.info("Access token store: PostgreSQL (Orbit database)");
        return new JdbcAccessTokenStore(orbitJdbcTemplate, migrator);
    }

    @Bean
    @ConditionalOnProperty(prefix = "db", name = "enabled", havingValue = "false", matchIfMissing = true)
    public AccessTokenStore inMemoryAccessTokenStore() {
        log.warn("db.enabled=false - using in-memory access token store (tokens are lost on restart)");
        return new InMemoryAccessTokenStore();
    }

    @Bean
    public AccessTokenService accessTokenService(AccessTokenStore store, AccessTokenProperties props) {
        return new AccessTokenService(store, props, Clock.systemUTC());
    }

    @Bean
    @ConditionalOnProperty(prefix = "db", name = "enabled", havingValue = "true")
    public AccessTokenUsageStore usageStore(@Qualifier("orbitJdbcTemplate") JdbcTemplate orbitJdbcTemplate,
                                            OrbitDatabaseMigrator migrator, AccessTokenProperties props) {
        if (!props.getUsageAudit().isEnabled()) {
            log.info("Access token usage journal: disabled (orbit.access-tokens.usage-audit.enabled=false)");
            return new NoopAccessTokenUsageStore();
        }
        log.info("Access token usage journal: PostgreSQL, retention {} days", props.getUsageAudit().getRetentionDays());
        return new JdbcAccessTokenUsageStore(orbitJdbcTemplate, migrator);
    }

    @Bean
    @ConditionalOnProperty(prefix = "db", name = "enabled", havingValue = "false", matchIfMissing = true)
    public AccessTokenUsageStore noopUsageStore(AccessTokenProperties props) {
        if (props.getUsageAudit().isEnabled()) {
            log.warn("db.enabled=false - access token usage journal is inactive (it requires the PostgreSQL store)");
        }
        return new NoopAccessTokenUsageStore();
    }

    @Bean
    public AccessTokenUsageService accessTokenUsageService(AccessTokenUsageStore usageStore, AccessTokenProperties props) {
        return new AccessTokenUsageService(usageStore, props, Clock.systemUTC());
    }
}
