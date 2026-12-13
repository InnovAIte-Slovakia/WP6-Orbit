package sk.innovaite.orbit.accesstoken;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import sk.innovaite.orbit.config.OrbitDatabaseMigrator;
import sk.innovaite.orbit.config.OrbitDbProperties;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Flyway V1-V3 + JdbcAccessTokenStore + usage journal (real PostgreSQL)")
class JdbcAccessTokenStoreTest {

    private String schema;
    private HikariDataSource ds;
    private JdbcTemplate jdbc;
    private OrbitDatabaseMigrator migrator;
    private JdbcAccessTokenStore store;

    private static HikariDataSource pool(String schema, int size) {
        HikariConfig c = new HikariConfig();
        c.setJdbcUrl(PostgresTestSupport.url() + (PostgresTestSupport.url().contains("?") ? "&" : "?")
                + "currentSchema=" + schema);
        c.setUsername(PostgresTestSupport.user());
        c.setPassword(PostgresTestSupport.password());
        c.setMaximumPoolSize(size);
        c.setConnectionTimeout(3000);
        return new HikariDataSource(c);
    }

    private static OrbitDbProperties props(String schema) {
        OrbitDbProperties p = new OrbitDbProperties();
        p.setSchema(schema);
        return p;
    }

    @BeforeEach
    void setUp() {
        PostgresTestSupport.require();
        schema = PostgresTestSupport.newSchema();
        ds = pool(schema, 20);
        jdbc = new JdbcTemplate(ds);
        migrator = new OrbitDatabaseMigrator(ds, props(schema));
        assertThat(migrator.migrate()).isTrue();
        store = new JdbcAccessTokenStore(jdbc, migrator);
    }

    @AfterEach
    void tearDown() {
        if (ds != null) {
            ds.close();
            PostgresTestSupport.dropSchema(schema);
        }
    }

    private static AccessTokenRecord record(String owner, String name) {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        return AccessTokenRecord.builder().id(UUID.randomUUID().toString()).name(name).ownerSub(owner)
                .ownerUsername(owner + "-user").tokenHash(AccessTokenService.hash(UUID.randomUUID().toString()))
                .displayPrefix("orbpat_abcd").scopes(new ArrayList<>(List.of("manage:read")))
                .ownerRolesSnapshot(new ArrayList<>(List.of("orbitManagement"))).createdAt(now)
                .expiresAt(now.plus(30, ChronoUnit.DAYS)).build();
    }

    // ── Flyway ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("V1 creates the table, constraints and indexes and records itself in flyway_schema_history")
    void migrationV1() {
        assertThat(migrator.isReady()).isTrue();
        assertThat(migrator.getVersion()).isEqualTo("3");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.tables WHERE table_schema = ? "
                + "AND table_name IN ('access_token', 'flyway_schema_history')", Integer.class, schema)).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname = ?", String.class, schema))
                .contains("uq_access_token_owner_name", "idx_access_token_owner", "idx_access_token_expires",
                        "uq_access_token_hash");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '1' AND success",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("V2 makes expires_at nullable and keeps ck_access_token_expiry guarding dated tokens")
    void migrationV2() {
        assertThat(jdbc.queryForObject("SELECT is_nullable FROM information_schema.columns WHERE table_schema = ? "
                + "AND table_name = 'access_token' AND column_name = 'expires_at'", String.class, schema))
                .isEqualTo("YES");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_constraint WHERE conname = 'ck_access_token_expiry'",
                Integer.class)).isEqualTo(1);
        AccessTokenRecord bad = record("u1", "bad").toBuilder()
                .expiresAt(Instant.now().minus(1, ChronoUnit.DAYS)).build();
        assertThatThrownBy(() -> store.insert(bad, 20)).isInstanceOf(RuntimeException.class);
        assertThat(store.insert(record("u1", "never").toBuilder().expiresAt(null).build(), 20))
                .isEqualTo(AccessTokenStore.InsertResult.CREATED);
    }

    @Test
    @DisplayName("running the migration again is a no-op")
    void migrationIdempotent() {
        assertThat(migrator.migrate()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE success", Integer.class))
                .isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '1'",
                Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("two replicas migrating at the same time migrate once")
    void concurrentMigration() throws Exception {
        String other = PostgresTestSupport.newSchema();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        List<HikariDataSource> sources = new ArrayList<>();
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                HikariDataSource d = pool(other, 2);
                sources.add(d);
                OrbitDatabaseMigrator m = new OrbitDatabaseMigrator(d, props(other));
                results.add(pool.submit(m::migrate));
            }
            for (Future<Boolean> f : results) {
                assertThat(f.get()).isTrue();
            }
            assertThat(new JdbcTemplate(sources.get(0)).queryForObject(
                    "SELECT count(*) FROM flyway_schema_history WHERE version = '1'", Integer.class)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
            sources.forEach(HikariDataSource::close);
            PostgresTestSupport.dropSchema(other);
        }
    }

    @Test
    @DisplayName("the migrator never throws and reports not-ready when the database is unreachable")
    void migratorDoesNotThrowWhenDown() {
        HikariConfig c = new HikariConfig();
        c.setJdbcUrl("jdbc:postgresql://127.0.0.1:1/orbit");
        c.setUsername("x");
        c.setPassword("x");
        c.setConnectionTimeout(1000);
        c.setInitializationFailTimeout(-1);
        try (HikariDataSource dead = new HikariDataSource(c)) {
            OrbitDatabaseMigrator m = new OrbitDatabaseMigrator(dead, props("orbit"));

            assertThat(m.migrate()).isFalse();
            assertThat(m.isReady()).isFalse();
            JdbcAccessTokenStore deadStore = new JdbcAccessTokenStore(new JdbcTemplate(dead), m);
            assertThat(deadStore.isAvailable()).isFalse();
            assertThatThrownBy(() -> deadStore.findByHash("x")).isInstanceOf(AccessTokenException.class)
                    .extracting(e -> ((AccessTokenException) e).getStatus().value()).isEqualTo(503);
        }
    }

    // ── store ──────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("insert, find by hash / id+owner, list, round-trip of arrays and timestamps")
    void roundTrip() {
        AccessTokenRecord r = record("u1", "ci job");
        assertThat(store.insert(r, 20)).isEqualTo(AccessTokenStore.InsertResult.CREATED);

        AccessTokenRecord byHash = store.findByHash(r.getTokenHash()).orElseThrow();
        assertThat(byHash.getId()).isEqualTo(r.getId());
        assertThat(byHash.getScopes()).containsExactly("manage:read");
        assertThat(byHash.getOwnerRolesSnapshot()).containsExactly("orbitManagement");
        assertThat(byHash.getExpiresAt()).isEqualTo(r.getExpiresAt());
        assertThat(byHash.getLastUsedAt()).isNull();

        assertThat(store.findByIdAndOwner(r.getId(), "u1")).isPresent();
        assertThat(store.findByIdAndOwner(r.getId(), "someone-else")).isEmpty();
        assertThat(store.findByIdAndOwner("not-a-uuid", "u1")).isEmpty();
        assertThat(store.findByHash("0".repeat(64))).isEmpty();
        assertThat(store.listByOwner("u1")).hasSize(1);
        assertThat(store.listByOwner("u2")).isEmpty();
    }

    @Test
    @DisplayName("the token itself is never stored, only the hash")
    void onlyHashStored() {
        AccessTokenService svc = new AccessTokenService(store, new AccessTokenProperties(), Clock.systemUTC());
        var issued = svc.create("u1", "alice", List.of("orbitManagement"), "cijob", List.of("manage:read"), 30);

        String dump = jdbc.queryForList("SELECT t::text FROM access_token t", String.class).toString();

        assertThat(dump).doesNotContain(issued.token());
        assertThat(dump).contains(AccessTokenService.hash(issued.token()));
    }

    @Test
    @DisplayName("name is unique per user, case-insensitive; other users may reuse it")
    void uniqueName() {
        assertThat(store.insert(record("u1", "Build"), 20)).isEqualTo(AccessTokenStore.InsertResult.CREATED);
        assertThat(store.insert(record("u1", "build"), 20)).isEqualTo(AccessTokenStore.InsertResult.NAME_TAKEN);
        assertThat(store.insert(record("u2", "build"), 20)).isEqualTo(AccessTokenStore.InsertResult.CREATED);
        assertThat(store.listByOwner("u1")).hasSize(1);
    }

    @Test
    @DisplayName("the per-user limit holds under parallel creation from many threads")
    void limitUnderConcurrency() throws Exception {
        int limit = 5;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        AtomicInteger created = new AtomicInteger();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                int n = i;
                futures.add(pool.submit(() -> {
                    if (store.insert(record("racer", "token-" + n), limit) == AccessTokenStore.InsertResult.CREATED) {
                        created.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : futures) {
                f.get();
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(created.get()).isEqualTo(limit);
        assertThat(store.listByOwner("racer")).hasSize(limit);
        assertThat(store.insert(record("other", "token-x"), limit)).isEqualTo(AccessTokenStore.InsertResult.CREATED);
    }

    @Test
    @DisplayName("rotate replaces the secret, resets lastUsedAt and is owner-scoped")
    void rotate() {
        AccessTokenRecord r = record("u1", "ci job");
        store.insert(r, 20);
        store.touchLastUsed(r.getId(), Instant.now(), Instant.now().plusSeconds(1));
        assertThat(store.findByIdAndOwner(r.getId(), "u1").orElseThrow().getLastUsedAt()).isNotNull();

        AccessTokenRecord rotated = r.toBuilder().tokenHash(AccessTokenService.hash("new")).displayPrefix("orbpat_new0")
                .scopes(new ArrayList<>()).expiresAt(r.getExpiresAt().plus(10, ChronoUnit.DAYS))
                .rotatedAt(Instant.now().truncatedTo(ChronoUnit.MILLIS)).build();

        assertThat(store.updateSecret(rotated.toBuilder().ownerSub("intruder").build())).isFalse();
        assertThat(store.updateSecret(rotated)).isTrue();

        assertThat(store.findByHash(r.getTokenHash())).isEmpty();
        AccessTokenRecord after = store.findByHash(rotated.getTokenHash()).orElseThrow();
        assertThat(after.getScopes()).isEmpty();
        assertThat(after.getLastUsedAt()).isNull();
        assertThat(after.getRotatedAt()).isNotNull();
        assertThat(after.getName()).isEqualTo("ci job");
    }

    @Test
    @DisplayName("delete is owner-scoped")
    void delete() {
        AccessTokenRecord r = record("u1", "ci job");
        store.insert(r, 20);

        assertThat(store.delete(r.getId(), "intruder")).isFalse();
        assertThat(store.delete("not-a-uuid", "u1")).isFalse();
        assertThat(store.delete(r.getId(), "u1")).isTrue();
        assertThat(store.delete(r.getId(), "u1")).isFalse();
        assertThat(store.findByHash(r.getTokenHash())).isEmpty();
    }

    @Test
    @DisplayName("lastUsedAt is throttled in SQL")
    void touchThrottle() {
        AccessTokenRecord r = record("u1", "ci job");
        store.insert(r, 20);
        Instant first = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        Instant tenMinutesAgo = first.minus(Duration.ofMinutes(10));

        store.touchLastUsed(r.getId(), first, tenMinutesAgo);
        store.touchLastUsed(r.getId(), first.plusSeconds(5), tenMinutesAgo);

        assertThat(store.findByIdAndOwner(r.getId(), "u1").orElseThrow().getLastUsedAt()).isEqualTo(first);

        store.touchLastUsed(r.getId(), first.plus(Duration.ofMinutes(11)), first.plus(Duration.ofMinutes(1)));
        assertThat(store.findByIdAndOwner(r.getId(), "u1").orElseThrow().getLastUsedAt())
                .isEqualTo(first.plus(Duration.ofMinutes(11)));
    }

    @Test
    @DisplayName("purge deletes only tokens expired before the threshold")
    void purge() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        AccessTokenRecord old = record("u1", "old").toBuilder().createdAt(now.minus(100, ChronoUnit.DAYS))
                .expiresAt(now.minus(50, ChronoUnit.DAYS)).build();
        AccessTokenRecord recent = record("u1", "recent").toBuilder().createdAt(now.minus(20, ChronoUnit.DAYS))
                .expiresAt(now.minus(1, ChronoUnit.DAYS)).build();
        store.insert(old, 20);
        store.insert(recent, 20);
        store.insert(record("u1", "live"), 20);

        assertThat(store.purgeExpired(now.minus(30, ChronoUnit.DAYS))).isEqualTo(1);

        assertThat(store.listByOwner("u1")).extracting(AccessTokenRecord::getName)
                .containsExactlyInAnyOrder("recent", "live");
    }

    @Test
    @DisplayName("a NULL expires_at round-trips through insert, find, list and rotate")
    void nullExpiryRoundTrip() {
        AccessTokenRecord never = record("u1", "never").toBuilder().expiresAt(null).build();
        assertThat(store.insert(never, 20)).isEqualTo(AccessTokenStore.InsertResult.CREATED);

        assertThat(jdbc.queryForObject("SELECT expires_at IS NULL FROM access_token WHERE id = ?", Boolean.class,
                UUID.fromString(never.getId()))).isTrue();
        assertThat(store.findByHash(never.getTokenHash()).orElseThrow().getExpiresAt()).isNull();
        assertThat(store.findByIdAndOwner(never.getId(), "u1").orElseThrow().getExpiresAt()).isNull();
        assertThat(store.listByOwner("u1")).extracting(AccessTokenRecord::getExpiresAt).containsOnlyNulls();

        // dated -> NULL on rotate, and NULL -> dated
        AccessTokenRecord dated = record("u1", "dated");
        store.insert(dated, 20);
        AccessTokenRecord toNull = dated.toBuilder().tokenHash(AccessTokenService.hash("n1")).expiresAt(null)
                .rotatedAt(Instant.now().truncatedTo(ChronoUnit.MILLIS)).build();
        assertThat(store.updateSecret(toNull)).isTrue();
        assertThat(store.findByHash(toNull.getTokenHash()).orElseThrow().getExpiresAt()).isNull();

        Instant newExpiry = Instant.now().plus(5, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
        AccessTokenRecord toDated = toNull.toBuilder().tokenHash(AccessTokenService.hash("n2")).expiresAt(newExpiry)
                .build();
        assertThat(store.updateSecret(toDated)).isTrue();
        assertThat(store.findByHash(toDated.getTokenHash()).orElseThrow().getExpiresAt()).isEqualTo(newExpiry);
    }

    @Test
    @DisplayName("purge never deletes tokens with a NULL expiry")
    void purgeSkipsNullExpiry() {
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);
        store.insert(record("u1", "never").toBuilder().expiresAt(null).build(), 20);
        store.insert(record("u1", "old").toBuilder().createdAt(now.minus(100, ChronoUnit.DAYS))
                .expiresAt(now.minus(50, ChronoUnit.DAYS)).build(), 20);

        assertThat(store.purgeExpired(now.plus(3650, ChronoUnit.DAYS))).isGreaterThanOrEqualTo(1);

        assertThat(store.listByOwner("u1")).extracting(AccessTokenRecord::getName).containsExactly("never");
    }

    @Test
    @DisplayName("two replicas share one store: a revocation through one is seen by the other at once")
    void twoReplicas() {
        HikariDataSource ds2 = pool(schema, 5);
        try {
            AccessTokenProperties p = new AccessTokenProperties();
            AccessTokenService a = new AccessTokenService(store, p, Clock.systemUTC());
            OrbitDatabaseMigrator m2 = new OrbitDatabaseMigrator(ds2, props(schema));
            assertThat(m2.migrate()).isTrue();
            AccessTokenService b = new AccessTokenService(new JdbcAccessTokenStore(new JdbcTemplate(ds2), m2), p,
                    Clock.systemUTC());

            var issued = a.create("u1", "alice", List.of("orbitManagement"), "cijob", List.of("manage:write"), 30);
            assertThat(b.authenticate(issued.token())).isPresent();

            a.delete("u1", issued.record().getId());
            assertThat(b.authenticate(issued.token())).isEmpty();

            var again = b.create("u1", "alice", List.of("orbitManagement"), "cijob", List.of(), 30);
            var rotated = a.rotate("u1", List.of("orbitManagement"), again.record().getId(), 10);
            assertThat(b.authenticate(again.token())).isEmpty();
            assertThat(b.authenticate(rotated.token())).isPresent();
        } finally {
            ds2.close();
        }
    }

    // ── usage journal (V3) ─────────────────────────────────────────────────────

    private JdbcAccessTokenUsageStore usageStore() {
        return new JdbcAccessTokenUsageStore(jdbc, migrator);
    }

    @Test
    @DisplayName("V3 creates the append-only access_token_usage table with soft token reference and indexes")
    void migrationV3() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '3' AND success",
                Integer.class)).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_schema = ? "
                + "AND table_name = 'access_token_usage'", String.class, schema))
                .contains("id", "token_id", "owner_sub", "method", "path", "http_status", "ts");
        assertThat(jdbc.queryForObject("SELECT is_nullable FROM information_schema.columns WHERE table_schema = ? "
                + "AND table_name = 'access_token_usage' AND column_name = 'token_id'", String.class, schema))
                .isEqualTo("YES");
        assertThat(jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname = ? "
                + "AND tablename = 'access_token_usage'", String.class, schema))
                .contains("idx_access_token_usage_token_ts", "idx_access_token_usage_owner");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_constraint WHERE contype = 'f' "
                + "AND conrelid = 'access_token_usage'::regclass", Integer.class)).isZero();
    }

    @Test
    @DisplayName("journal rows round-trip: authenticated and denied (NULL ids + display prefix)")
    void usageRoundTrip() {
        JdbcAccessTokenUsageStore usage = usageStore();
        String tokenId = UUID.randomUUID().toString();
        Instant now = Instant.now().truncatedTo(ChronoUnit.MILLIS);

        usage.append(new AccessTokenUsageStore.Entry(tokenId, "u1", null, "GET", "/orbit/api/x", 403, now));
        usage.append(new AccessTokenUsageStore.Entry(null, null, "orbpat_abcd", "POST", "/orbit/api/y", 401, now));

        var ok = jdbc.queryForMap("SELECT * FROM access_token_usage WHERE token_id IS NOT NULL");
        assertThat(ok.get("owner_sub")).isEqualTo("u1");
        assertThat(ok.get("method")).isEqualTo("GET");
        assertThat(ok.get("path")).isEqualTo("/orbit/api/x");
        assertThat(ok.get("http_status")).isEqualTo(403);
        var denied = jdbc.queryForMap("SELECT * FROM access_token_usage WHERE token_id IS NULL");
        assertThat(denied.get("owner_sub")).isNull();
        assertThat(denied.get("display_prefix")).isEqualTo("orbpat_abcd");
        assertThat(denied.get("http_status")).isEqualTo(401);
    }

    @Test
    @DisplayName("journal purge removes only rows strictly older than the threshold")
    void usagePurgeBoundary() {
        JdbcAccessTokenUsageStore usage = usageStore();
        Instant threshold = Instant.now().minus(90, ChronoUnit.DAYS).truncatedTo(ChronoUnit.MILLIS);
        for (Instant ts : List.of(threshold.minusMillis(1), threshold, threshold.plusMillis(1))) {
            usage.append(new AccessTokenUsageStore.Entry(null, null, "orbpat_abcd", "GET", "/p", 401, ts));
        }

        assertThat(usage.purgeOlderThan(threshold)).isEqualTo(1);

        assertThat(jdbc.queryForList("SELECT ts FROM access_token_usage", java.sql.Timestamp.class))
                .extracting(java.sql.Timestamp::toInstant).containsExactlyInAnyOrder(threshold, threshold.plusMillis(1));
    }

    @Test
    @DisplayName("deleting or rotating a token leaves its journal rows intact")
    void usageSurvivesTokenLifecycle() {
        AccessTokenRecord r = record("u1", "ci job");
        store.insert(r, 20);
        usageStore().append(new AccessTokenUsageStore.Entry(r.getId(), "u1", null, "GET", "/p", 200, Instant.now()));

        store.updateSecret(r.toBuilder().tokenHash(AccessTokenService.hash("new")).rotatedAt(Instant.now()).build());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM access_token_usage", Integer.class)).isEqualTo(1);
        assertThat(store.delete(r.getId(), "u1")).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM access_token_usage WHERE token_id = ?::uuid",
                Integer.class, r.getId())).isEqualTo(1);
    }

    @Test
    @DisplayName("an unavailable database makes the journal throw, the service swallows it (fail-open)")
    void usageUnavailable() {
        ds.close();
        AccessTokenUsageService service = new AccessTokenUsageService(usageStore(), new AccessTokenProperties(), Clock.systemUTC());

        service.recordDenied("orbpat_abcd", "GET", "/p");
        service.purge();
    }
}
