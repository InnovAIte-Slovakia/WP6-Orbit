package sk.innovaite.orbit.accesstoken;

import java.time.Instant;

/** Journal store used when the journal is disabled or there is no database: writes and purges nothing. */
public class NoopAccessTokenUsageStore implements AccessTokenUsageStore {

    @Override
    public boolean isActive() {
        return false;
    }

    @Override
    public void append(Entry entry) {
        // intentionally empty
    }

    @Override
    public int purgeOlderThan(Instant threshold) {
        return 0;
    }
}
