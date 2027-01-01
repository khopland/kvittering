package io.github.khopland.kvittering;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Operational / administrative queries and interventions on the Kvittering Postgres store.
 */
public final class KvitteringAdmin {

    private final PostgresIdempotencyStore store;
    private final CompletionNotifier notifier;
    private final KvitteringObserver observer;
    private final int sweepBatchSize;

    KvitteringAdmin(
            PostgresIdempotencyStore store,
            CompletionNotifier notifier,
            KvitteringObserver observer,
            int sweepBatchSize) {
        this.store = Objects.requireNonNull(store, "store");
        this.notifier = Objects.requireNonNull(notifier, "notifier");
        this.observer = Objects.requireNonNull(observer, "observer");
        this.sweepBatchSize = sweepBatchSize;
    }

    public Optional<IdempotencyRecord> inspect(IdempotencyKey key) {
        return store.inspect(key);
    }

    public List<IdempotencyRecord> listInProgress(int limit) {
        return store.listInProgress(limit);
    }

    public List<IdempotencyRecord> listExpiredInProgress(int limit) {
        return store.listExpiredInProgress(limit);
    }

    public List<IdempotencyRecord> listRecent(int limit) {
        return store.listRecent(limit);
    }

    /**
     * Unconditionally deletes an {@code IN_PROGRESS} record (ignoring fence token) so a stuck request can be
     * retried immediately, and notifies waiting nodes.
     */
    public boolean forceUnlock(IdempotencyKey key) {
        boolean deleted = store.forceUnlock(key);
        if (deleted) {
            notifier.notifyChange(key);
        }
        return deleted;
    }

    /** Deletes a record regardless of status ({@code IN_PROGRESS} or {@code COMPLETED}). */
    public boolean delete(IdempotencyKey key) {
        boolean deleted = store.forceDelete(key);
        if (deleted) {
            notifier.notifyChange(key);
        }
        return deleted;
    }

    /** Drains all expired {@code COMPLETED} rows in bounded batches and returns the total removed. */
    public int purgeExpired() {
        int total = 0;
        int deleted;
        do {
            deleted = store.sweepExpired(sweepBatchSize);
            total += deleted;
        } while (deleted == sweepBatchSize);
        if (total > 0) {
            observer.onSwept(total);
        }
        return total;
    }
}
