package sk.innovaite.orbit.accesstoken;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("AccessTokenService")
class AccessTokenServiceTest {

    private static final List<String> MANAGER = List.of("orbitManagement");
    private static final List<String> PLAIN = List.of();

    private InMemoryAccessTokenStore store;
    private AccessTokenProperties props;
    private MutableClock clock;
    private AccessTokenService service;

    @BeforeEach
    void setUp() {
        store = new InMemoryAccessTokenStore();
        props = new AccessTokenProperties();
        clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        service = new AccessTokenService(store, props, clock);
    }

    @Test
    @DisplayName("create returns a prefixed token and stores only its hash")
    void createStoresOnlyHash() {
        var issued = service.create("u1", "alice", MANAGER, "cijob", List.of("manage:read"), 30);

        assertThat(issued.token()).startsWith("orbpat_").hasSize(7 + 43);
        AccessTokenRecord rec = store.listByOwner("u1").get(0);
        assertThat(rec.getTokenHash()).isEqualTo(AccessTokenService.hash(issued.token()));
        assertThat(rec.toString()).doesNotContain(issued.token());
        assertThat(rec.getDisplayPrefix()).isEqualTo(issued.token().substring(0, 11));
        assertThat(rec.getExpiresAt()).isEqualTo(clock.instant().plus(Duration.ofDays(30)));
    }

    @Test
    @DisplayName("authenticate accepts a valid token and rejects unknown ones")
    void authenticate() {
        var issued = service.create("u1", "alice", MANAGER, "cijob", List.of("manage:write"), 30);

        assertThat(service.authenticate(issued.token())).isPresent();
        assertThat(service.authenticate(issued.token() + "x")).isEmpty();
        assertThat(service.authenticate("orbpat_unknown")).isEmpty();
        assertThat(service.authenticate("eyJhbGciOi.jwt.like")).isEmpty();
        assertThat(service.authenticate(null)).isEmpty();
    }

    @Test
    @DisplayName("expired token is rejected")
    void expired() {
        var issued = service.create("u1", "alice", MANAGER, "cijob", List.of(), 1);
        clock.advance(Duration.ofDays(2));

        assertThat(service.authenticate(issued.token())).isEmpty();
        assertThat(service.statusOf(service.list("u1").get(0))).isEqualTo(AccessTokenService.Status.EXPIRED);
    }

    @Test
    @DisplayName("status is EXPIRING within 7 days of expiry")
    void expiring() {
        service.create("u1", "alice", MANAGER, "cijob", List.of(), 5);

        assertThat(service.statusOf(service.list("u1").get(0))).isEqualTo(AccessTokenService.Status.EXPIRING);
    }

    @Test
    @DisplayName("lifetime must be within 1..max, no never-expiring token")
    void lifetimeBounds() {
        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "cijob", List.of(), null))
                .isInstanceOf(AccessTokenException.class);
        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "cijob", List.of(), 0))
                .isInstanceOf(AccessTokenException.class);
        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "cijob", List.of(), 366))
                .isInstanceOf(AccessTokenException.class);
        assertThat(service.create("u1", "a", MANAGER, "ok1", List.of(), 365)).isNotNull();
    }

    @Test
    @DisplayName("name must be 3..60 characters and unique per user")
    void names() {
        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "ab", List.of(), 30))
                .isInstanceOf(AccessTokenException.class);
        service.create("u1", "a", MANAGER, "build", List.of(), 30);
        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "BUILD", List.of(), 30))
                .isInstanceOf(AccessTokenException.class).hasMessageContaining("already");
        assertThat(service.create("u2", "b", MANAGER, "build", List.of(), 30)).isNotNull();
    }

    @Test
    @DisplayName("per-user limit is enforced")
    void limit() {
        props.setMaxPerUser(2);
        service.create("u1", "a", MANAGER, "one", List.of(), 30);
        service.create("u1", "a", MANAGER, "two", List.of(), 30);

        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "three", List.of(), 30))
                .isInstanceOf(AccessTokenException.class).hasMessageContaining("limit");
        assertThat(service.create("u2", "b", MANAGER, "one", List.of(), 30)).isNotNull();
    }

    @Test
    @DisplayName("scopes are capped by the creator's roles")
    void scopesCapped() {
        assertThatThrownBy(() -> service.create("u1", "a", PLAIN, "cijob", List.of("manage:read"), 30))
                .isInstanceOf(AccessTokenException.class).hasMessageContaining("not allowed");
        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "cijob", List.of("bogus"), 30))
                .isInstanceOf(AccessTokenException.class);
        assertThat(service.create("u1", "a", PLAIN, "identity", List.of(), 30).record().getScopes()).isEmpty();
    }

    @Test
    @DisplayName("rotate invalidates the old secret and keeps id, name and scopes")
    void rotate() {
        var first = service.create("u1", "a", MANAGER, "cijob", List.of("manage:write"), 30);
        clock.advance(Duration.ofDays(1));

        var second = service.rotate("u1", MANAGER, first.record().getId(), null);

        assertThat(second.token()).isNotEqualTo(first.token());
        assertThat(second.record().getId()).isEqualTo(first.record().getId());
        assertThat(second.record().getScopes()).containsExactly("manage:write");
        assertThat(service.authenticate(first.token())).isEmpty();
        assertThat(service.authenticate(second.token())).isPresent();
        // no lifetime input: the stored expiry is preserved (created 1 day ago with 30 days)
        assertThat(second.record().getExpiresAt()).isEqualTo(first.record().getExpiresAt());
        assertThat(second.record().getRotatedAt()).isEqualTo(clock.instant());
    }

    // ── never-expiring tokens ──────────────────────────────────────────────────

    @Test
    @DisplayName("create with unlimited=true stores no expiry, is ACTIVE and authenticates at any later time")
    void createUnlimited() {
        var issued = service.create("u1", "a", MANAGER, "forever", List.of("manage:read"), null, true);

        assertThat(issued.record().getExpiresAt()).isNull();
        assertThat(service.statusOf(issued.record())).isEqualTo(AccessTokenService.Status.ACTIVE);
        clock.advance(Duration.ofDays(5000));
        assertThat(service.statusOf(issued.record())).isEqualTo(AccessTokenService.Status.ACTIVE);
        assertThat(service.authenticate(issued.token())).isPresent();
    }

    @Test
    @DisplayName("unlimited=false behaves like absent: a lifetime is still required")
    void unlimitedFalse() {
        assertThat(service.create("u1", "a", MANAGER, "dated", List.of(), 30, false).record().getExpiresAt())
                .isNotNull();
        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "nolife", List.of(), null, false))
                .isInstanceOf(AccessTokenException.class);
    }

    @Test
    @DisplayName("create: unlimited together with expiresInDays, or while disabled, is a 400")
    void createUnlimitedRejected() {
        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "both", List.of(), 30, true))
                .isInstanceOfSatisfying(AccessTokenException.class, e -> assertThat(e.getStatus().value()).isEqualTo(400));
        props.setUnlimitedLifetimeAllowed(false);
        assertThatThrownBy(() -> service.create("u1", "a", MANAGER, "off", List.of(), null, true))
                .isInstanceOfSatisfying(AccessTokenException.class, e -> assertThat(e.getStatus().value()).isEqualTo(400));
        assertThat(service.create("u1", "a", MANAGER, "dated", List.of(), 30, null)).isNotNull();
    }

    @Test
    @DisplayName("rotate: no input keeps a never-expiring token never-expiring")
    void rotateKeepsUnlimited() {
        var first = service.create("u1", "a", MANAGER, "forever", List.of(), null, true);

        var second = service.rotate("u1", MANAGER, first.record().getId(), null, null);

        assertThat(second.record().getExpiresAt()).isNull();
        assertThat(service.authenticate(second.token())).isPresent();
    }

    @Test
    @DisplayName("rotate: explicit expiresInDays re-dates a never-expiring token; unlimited=true nulls a dated one")
    void rotateChangesLifetime() {
        var never = service.create("u1", "a", MANAGER, "forever", List.of(), null, true);
        var redated = service.rotate("u1", MANAGER, never.record().getId(), 10, null);
        assertThat(redated.record().getExpiresAt()).isEqualTo(clock.instant().plus(Duration.ofDays(10)));

        var nulled = service.rotate("u1", MANAGER, redated.record().getId(), null, true);
        assertThat(nulled.record().getExpiresAt()).isNull();
    }

    @Test
    @DisplayName("rotate: unlimited together with expiresInDays, or while disabled, is a 400 and changes nothing")
    void rotateUnlimitedRejected() {
        var dated = service.create("u1", "a", MANAGER, "dated", List.of(), 30);
        String id = dated.record().getId();

        assertThatThrownBy(() -> service.rotate("u1", MANAGER, id, 10, true))
                .isInstanceOfSatisfying(AccessTokenException.class, e -> assertThat(e.getStatus().value()).isEqualTo(400));
        props.setUnlimitedLifetimeAllowed(false);
        assertThatThrownBy(() -> service.rotate("u1", MANAGER, id, null, true))
                .isInstanceOfSatisfying(AccessTokenException.class, e -> assertThat(e.getStatus().value()).isEqualTo(400));
        assertThat(service.authenticate(dated.token())).isPresent();
    }

    @Test
    @DisplayName("with the flag off, existing never-expiring tokens keep working and may be rotated without input")
    void flagOffKeepsExistingUnlimited() {
        var never = service.create("u1", "a", MANAGER, "forever", List.of(), null, true);
        props.setUnlimitedLifetimeAllowed(false);

        assertThat(service.authenticate(never.token())).isPresent();
        assertThat(service.rotate("u1", MANAGER, never.record().getId(), null, null).record().getExpiresAt()).isNull();
    }

    @Test
    @DisplayName("purge never removes never-expiring tokens")
    void purgeSkipsUnlimited() {
        service.create("u1", "a", MANAGER, "forever", List.of(), null, true);
        service.create("u1", "a", MANAGER, "short", List.of(), 1);
        clock.advance(Duration.ofDays(1000));

        service.purgeExpired();

        assertThat(service.list("u1")).extracting(AccessTokenRecord::getName).containsExactly("forever");
    }

    @Test
    @DisplayName("rotate drops scopes the owner no longer may hold")
    void rotateDropsScopes() {
        var first = service.create("u1", "a", MANAGER, "cijob", List.of("manage:write"), 30);

        var second = service.rotate("u1", PLAIN, first.record().getId(), 10);

        assertThat(second.record().getScopes()).isEmpty();
    }

    @Test
    @DisplayName("delete removes the token; other users get not-found")
    void delete() {
        var issued = service.create("u1", "a", MANAGER, "cijob", List.of(), 30);
        String id = issued.record().getId();

        assertThatThrownBy(() -> service.delete("u2", id)).isInstanceOf(AccessTokenException.class)
                .extracting(e -> ((AccessTokenException) e).getStatus().value()).isEqualTo(404);
        assertThatThrownBy(() -> service.rotate("u2", MANAGER, id, 5)).isInstanceOf(AccessTokenException.class);

        service.delete("u1", id);

        assertThat(service.authenticate(issued.token())).isEmpty();
        assertThat(service.list("u1")).isEmpty();
        assertThat(store.listByOwner("u1")).isEmpty();
    }

    @Test
    @DisplayName("list is owner scoped")
    void listOwnerScoped() {
        service.create("u1", "a", MANAGER, "one", List.of(), 30);
        service.create("u2", "b", MANAGER, "two", List.of(), 30);

        assertThat(service.list("u1")).extracting(AccessTokenRecord::getName).containsExactly("one");
    }

    @Test
    @DisplayName("an unavailable store surfaces as 503 for management and authentication")
    void storeUnavailable() {
        FailingStore failing = new FailingStore();
        AccessTokenService svc = new AccessTokenService(failing, props, clock);
        failing.setFail(true);

        assertThatThrownBy(() -> svc.create("u1", "a", MANAGER, "cijob", List.of(), 30))
                .isInstanceOf(AccessTokenException.class)
                .extracting(e -> ((AccessTokenException) e).getStatus().value()).isEqualTo(503);
        assertThatThrownBy(() -> svc.authenticate("orbpat_whatever"))
                .isInstanceOf(AccessTokenException.class);
        assertThat(svc.isAvailable()).isFalse();
        failing.setFail(false);
        assertThat(svc.list("u1")).isEmpty();
        assertThat(svc.isAvailable()).isTrue();
    }

    @Test
    @DisplayName("revocation is effective immediately (no cache)")
    void revocationImmediate() {
        var issued = service.create("u1", "a", MANAGER, "cijob", List.of(), 30);
        assertThat(service.authenticate(issued.token())).isPresent();

        store.delete(issued.record().getId(), "u1");

        assertThat(service.authenticate(issued.token())).isEmpty();
    }

    @Test
    @DisplayName("lastUsedAt is written at most once per interval")
    void lastUsedThrottle() {
        CountingStore counting = new CountingStore();
        AccessTokenService svc = new AccessTokenService(counting, props, clock);
        var issued = svc.create("u1", "a", MANAGER, "cijob", List.of(), 30);

        svc.authenticate(issued.token());
        svc.authenticate(issued.token());
        assertThat(counting.touches()).isEqualTo(1);

        clock.advance(props.getLastUsedFlushInterval().plusSeconds(1));
        svc.authenticate(issued.token());
        assertThat(counting.touches()).isEqualTo(2);
        assertThat(svc.list("u1").get(0).getLastUsedAt()).isEqualTo(clock.instant());
    }

    @Test
    @DisplayName("purge removes tokens expired longer than the retention period")
    void purge() {
        service.create("u1", "a", MANAGER, "old", List.of(), 1);
        service.create("u1", "a", MANAGER, "fresh", List.of(), 365);
        clock.advance(Duration.ofDays(40));

        service.purgeExpired();

        assertThat(store.listByOwner("u1")).extracting(AccessTokenRecord::getName).containsExactly("fresh");
    }

    @Test
    @DisplayName("isToken only matches the orbpat_ prefix")
    void isToken() {
        assertThat(AccessTokenService.isToken("orbpat_abc")).isTrue();
        assertThat(AccessTokenService.isToken("eyJhbGci")).isFalse();
        assertThat(AccessTokenService.isToken(null)).isFalse();
    }

    // ── test doubles ───────────────────────────────────────────────────────────

    static final class MutableClock extends Clock {
        private final AtomicReference<Instant> now;

        MutableClock(Instant start) {
            this.now = new AtomicReference<>(start);
        }

        void advance(Duration d) {
            now.updateAndGet(i -> i.plus(d));
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    }

    /** Delegates to an in-memory store but throws 503 while {@code fail} is set. */
    static final class FailingStore implements AccessTokenStore {
        private final InMemoryAccessTokenStore delegate = new InMemoryAccessTokenStore();
        private volatile boolean fail;

        void setFail(boolean value) {
            this.fail = value;
        }

        private void check() {
            if (fail) {
                throw AccessTokenException.storage("Access token store is unavailable", null);
            }
        }

        @Override
        public boolean isPersistent() {
            return true;
        }

        @Override
        public boolean isAvailable() {
            return !fail;
        }

        @Override
        public InsertResult insert(AccessTokenRecord record, int maxPerUser) {
            check();
            return delegate.insert(record, maxPerUser);
        }

        @Override
        public Optional<AccessTokenRecord> findByHash(String tokenHash) {
            check();
            return delegate.findByHash(tokenHash);
        }

        @Override
        public Optional<AccessTokenRecord> findByIdAndOwner(String id, String ownerSub) {
            check();
            return delegate.findByIdAndOwner(id, ownerSub);
        }

        @Override
        public List<AccessTokenRecord> listByOwner(String ownerSub) {
            check();
            return delegate.listByOwner(ownerSub);
        }

        @Override
        public boolean updateSecret(AccessTokenRecord record) {
            check();
            return delegate.updateSecret(record);
        }

        @Override
        public boolean delete(String id, String ownerSub) {
            check();
            return delegate.delete(id, ownerSub);
        }

        @Override
        public void touchLastUsed(String id, Instant usedAt, Instant notBefore) {
            check();
            delegate.touchLastUsed(id, usedAt, notBefore);
        }

        @Override
        public int purgeExpired(Instant expiredBefore) {
            check();
            return delegate.purgeExpired(expiredBefore);
        }
    }

    /** Counts how often lastUsedAt is written; the throttle compares against the stored value. */
    static final class CountingStore extends InMemoryAccessTokenStore {
        private int touches;

        synchronized int touches() {
            return touches;
        }

        @Override
        public synchronized void touchLastUsed(String id, Instant usedAt, Instant notBefore) {
            Optional<AccessTokenRecord> before = findByIdAndOwnerAny(id);
            super.touchLastUsed(id, usedAt, notBefore);
            Optional<AccessTokenRecord> after = findByIdAndOwnerAny(id);
            if (before.isPresent() && after.isPresent()
                    && !java.util.Objects.equals(before.get().getLastUsedAt(), after.get().getLastUsedAt())) {
                touches++;
            }
        }

        private Optional<AccessTokenRecord> findByIdAndOwnerAny(String id) {
            return listByOwner("u1").stream().filter(r -> r.getId().equals(id)).findFirst();
        }
    }
}
