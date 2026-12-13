package sk.innovaite.orbit.accesstoken;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Non-persistent store used when {@code db.enabled=false} (local development) and in unit tests.
 * Enforces the same invariants as the database store.
 */
public class InMemoryAccessTokenStore implements AccessTokenStore {

    private final Map<String, AccessTokenRecord> records = new LinkedHashMap<>();

    @Override
    public boolean isPersistent() {
        return false;
    }

    @Override
    public boolean isAvailable() {
        return true;
    }

    @Override
    public synchronized InsertResult insert(AccessTokenRecord record, int maxPerUser) {
        List<AccessTokenRecord> owned = listByOwner(record.getOwnerSub());
        if (owned.size() >= maxPerUser) {
            return InsertResult.LIMIT_REACHED;
        }
        if (owned.stream().anyMatch(r -> r.getName().equalsIgnoreCase(record.getName()))) {
            return InsertResult.NAME_TAKEN;
        }
        records.put(record.getId(), copy(record));
        return InsertResult.CREATED;
    }

    @Override
    public synchronized Optional<AccessTokenRecord> findByHash(String tokenHash) {
        return records.values().stream().filter(r -> r.getTokenHash().equals(tokenHash)).findFirst().map(this::copy);
    }

    @Override
    public synchronized Optional<AccessTokenRecord> findByIdAndOwner(String id, String ownerSub) {
        return Optional.ofNullable(records.get(id)).filter(r -> r.getOwnerSub().equals(ownerSub)).map(this::copy);
    }

    @Override
    public synchronized List<AccessTokenRecord> listByOwner(String ownerSub) {
        List<AccessTokenRecord> result = new ArrayList<>();
        for (AccessTokenRecord r : records.values()) {
            if (r.getOwnerSub().equals(ownerSub)) {
                result.add(copy(r));
            }
        }
        result.sort(Comparator.comparing(AccessTokenRecord::getCreatedAt).reversed());
        return result;
    }

    @Override
    public synchronized boolean updateSecret(AccessTokenRecord record) {
        AccessTokenRecord existing = records.get(record.getId());
        if (existing == null || !existing.getOwnerSub().equals(record.getOwnerSub())) {
            return false;
        }
        existing.setTokenHash(record.getTokenHash());
        existing.setDisplayPrefix(record.getDisplayPrefix());
        existing.setScopes(new ArrayList<>(record.getScopes()));
        existing.setOwnerRolesSnapshot(new ArrayList<>(record.getOwnerRolesSnapshot()));
        existing.setExpiresAt(record.getExpiresAt());
        existing.setRotatedAt(record.getRotatedAt());
        existing.setLastUsedAt(null);
        return true;
    }

    @Override
    public synchronized boolean delete(String id, String ownerSub) {
        AccessTokenRecord existing = records.get(id);
        if (existing == null || !existing.getOwnerSub().equals(ownerSub)) {
            return false;
        }
        records.remove(id);
        return true;
    }

    @Override
    public synchronized void touchLastUsed(String id, Instant usedAt, Instant notBefore) {
        AccessTokenRecord existing = records.get(id);
        if (existing != null && (existing.getLastUsedAt() == null || existing.getLastUsedAt().isBefore(notBefore))) {
            existing.setLastUsedAt(usedAt);
        }
    }

    @Override
    public synchronized int purgeExpired(Instant expiredBefore) {
        int before = records.size();
        records.values().removeIf(r -> r.getExpiresAt() != null && r.getExpiresAt().isBefore(expiredBefore));
        return before - records.size();
    }

    private AccessTokenRecord copy(AccessTokenRecord r) {
        AccessTokenRecord c = r.toBuilder().build();
        c.setScopes(new ArrayList<>(r.getScopes()));
        c.setOwnerRolesSnapshot(new ArrayList<>(r.getOwnerRolesSnapshot()));
        return c;
    }
}
