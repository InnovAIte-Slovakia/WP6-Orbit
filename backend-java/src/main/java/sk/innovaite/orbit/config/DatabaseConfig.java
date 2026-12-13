package sk.innovaite.orbit.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.util.StringUtils;

import javax.sql.DataSource;
import java.util.regex.Pattern;

/**
 * Database configuration for ORBIT (vanilla JDBC, no Hibernate).
 * <ul>
 *   <li><b>Orbit database</b> ({@code db.*}): Orbit's own PostgreSQL database, schema managed by
 *       Flyway ({@link OrbitDatabaseMigrator}). Only created when {@code db.enabled=true}.</li>
 *   <li><b>Orbit logs database</b> ({@code db-orbit-logs.*}): external, read-only LLM logs.
 *       Flyway never touches it.</li>
 * </ul>
 */
@Configuration
@EnableTransactionManagement
public class DatabaseConfig {

    private static final Pattern SCHEMA_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");

    @Value("${db-orbit-logs.host:}")
    private String orbitLogsHost;

    @Value("${db-orbit-logs.port:5432}")
    private int orbitLogsPort;

    @Value("${db-orbit-logs.name:orbit_logs}")
    private String orbitLogsName;

    @Value("${db-orbit-logs.username:orbit_user}")
    private String orbitLogsUsername;

    @Value("${db-orbit-logs.password:}")
    private String orbitLogsPassword;

    @Value("${db-orbit-logs.pool-size:5}")
    private int orbitLogsPoolSize;

    @Value("${db-orbit-logs.ssl-mode:disable}")
    private String orbitLogsSslMode;

    /**
     * Orbit's own database (access tokens, ...): pooled, schema-scoped, created only when
     * {@code db.enabled=true}. Starts even when the database is down (initializationFailTimeout=-1).
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnProperty(prefix = "db", name = "enabled", havingValue = "true")
    public HikariDataSource orbitDataSource(OrbitDbProperties props) {
        if (!StringUtils.hasText(props.getHost())) {
            throw new IllegalStateException("db.enabled=true requires db.host (DB_HOST) to be set");
        }
        if (!SCHEMA_NAME.matcher(props.getSchema()).matches()) {
            throw new IllegalStateException("db.schema must be a plain identifier (letters, digits, underscore)");
        }
        HikariConfig config = new HikariConfig();
        config.setPoolName("orbit-db");
        config.setDriverClassName("org.postgresql.Driver");
        config.setJdbcUrl("jdbc:postgresql://" + props.getHost() + ":" + props.getPort() + "/" + props.getName()
                + "?sslmode=" + props.getSslMode() + "&currentSchema=" + props.getSchema()
                + "&ApplicationName=orbit-backend");
        config.setUsername(props.getUsername());
        config.setPassword(props.getPassword());
        config.setMaximumPoolSize(props.getPoolSize());
        config.setMinimumIdle(1);
        config.setConnectionTimeout(props.getConnectionTimeoutMs());
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    @Bean
    @ConditionalOnProperty(prefix = "db", name = "enabled", havingValue = "true")
    public JdbcTemplate orbitJdbcTemplate(@Qualifier("orbitDataSource") DataSource orbitDataSource) {
        return new JdbcTemplate(orbitDataSource);
    }

    @Bean
    @ConditionalOnProperty(prefix = "db", name = "enabled", havingValue = "true")
    public OrbitDatabaseMigrator orbitDatabaseMigrator(@Qualifier("orbitDataSource") DataSource orbitDataSource,
                                                       OrbitDbProperties props) {
        return new OrbitDatabaseMigrator(orbitDataSource, props);
    }

    @Bean
    public DataSource orbitLogsDataSource() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl("jdbc:postgresql://" + orbitLogsHost + ":" + orbitLogsPort + "/" + orbitLogsName + "?sslmode=" + orbitLogsSslMode);
        dataSource.setUsername(orbitLogsUsername);
        dataSource.setPassword(orbitLogsPassword);
        return dataSource;
    }

    @Bean
    public JdbcTemplate orbitLogsJdbcTemplate(DataSource orbitLogsDataSource) {
        return new JdbcTemplate(orbitLogsDataSource);
    }
}
