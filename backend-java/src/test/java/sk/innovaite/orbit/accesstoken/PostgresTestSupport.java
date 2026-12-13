package sk.innovaite.orbit.accesstoken;

import org.junit.jupiter.api.Assumptions;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;

/**
 * Access to a real PostgreSQL for the DB-backed tests. Testcontainers is not available offline, so the
 * tests read {@code ORBIT_TEST_DB_URL} (e.g. {@code jdbc:postgresql://127.0.0.1:55439/orbit}),
 * {@code ORBIT_TEST_DB_USER} and {@code ORBIT_TEST_DB_PASSWORD}. They are skipped when unset, unless
 * {@code ORBIT_TEST_DB_REQUIRED=true} (CI), in which case a missing database fails the build.
 *
 * <p>Local helper:
 * {@code docker run -d --rm --name orbit-it-pg -e POSTGRES_PASSWORD=<pw> -e POSTGRES_USER=orbit
 * -e POSTGRES_DB=orbit -p 127.0.0.1:55439:5432 postgres:16}.
 */
final class PostgresTestSupport {

    private PostgresTestSupport() {
    }

    static String url() {
        return System.getenv("ORBIT_TEST_DB_URL");
    }

    static String user() {
        return System.getenv().getOrDefault("ORBIT_TEST_DB_USER", "orbit");
    }

    static String password() {
        return System.getenv().getOrDefault("ORBIT_TEST_DB_PASSWORD", "");
    }

    /** Skip (or fail in CI) when no test database is configured. */
    static void require() {
        boolean configured = url() != null && !url().isBlank();
        if ("true".equalsIgnoreCase(System.getenv("ORBIT_TEST_DB_REQUIRED"))) {
            if (!configured) {
                throw new IllegalStateException("ORBIT_TEST_DB_REQUIRED=true but ORBIT_TEST_DB_URL is not set");
            }
            return;
        }
        Assumptions.assumeTrue(configured, "ORBIT_TEST_DB_URL not set - skipping PostgreSQL tests "
                + "(docker run postgres:16 and export ORBIT_TEST_DB_URL/USER/PASSWORD, see PostgresTestSupport)");
    }

    /** host of the configured URL. */
    static String host() {
        return url().replaceFirst("^jdbc:postgresql://([^:/]+).*$", "$1");
    }

    static int port() {
        String m = url().replaceFirst("^jdbc:postgresql://[^:/]+:(\\d+)/.*$", "$1");
        return Integer.parseInt(m);
    }

    static String dbName() {
        return url().replaceFirst("^.*/([^/?]+)(\\?.*)?$", "$1");
    }

    /** A unique schema name so tests never see each other's data. */
    static String newSchema() {
        return "t_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    }

    static void dropSchema(String schema) {
        if (schema == null || !schema.matches("t_[0-9a-f]{12}")) {
            throw new IllegalArgumentException("Refusing to drop non-test schema: " + schema);
        }
        try (Connection c = DriverManager.getConnection(url(), user(), password());
             Statement st = c.createStatement()) {
            st.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
        } catch (Exception e) {
            // best effort cleanup
        }
    }
}
