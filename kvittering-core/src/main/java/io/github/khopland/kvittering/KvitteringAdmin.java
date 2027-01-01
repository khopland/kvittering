package io.github.khopland.kvittering;

import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.IntConsumer;

/**
 * Operational / administrative queries and interventions on the Kvittering Postgres store.
 */
public final class KvitteringAdmin {

    private final PostgresIdempotencyStore store;
    private final IntConsumer onSwept;
    private final int sweepBatchSize;

    KvitteringAdmin(PostgresIdempotencyStore store, IntConsumer onSwept, int sweepBatchSize) {
        this.store = Objects.requireNonNull(store, "store");
        this.onSwept = Objects.requireNonNull(onSwept, "onSwept");
        this.sweepBatchSize = sweepBatchSize;
    }

    public Optional<IdempotencyRecord> inspect(IdempotencyKey key) {
        return store.inspect(key);
    }

    public List<IdempotencySummary> listInProgress(int limit) {
        return store.listInProgress(limit);
    }

    public List<IdempotencySummary> listExpiredInProgress(int limit) {
        return store.listExpiredInProgress(limit);
    }

    public List<IdempotencySummary> listRecent(int limit) {
        return store.listRecent(limit);
    }

    /**
     * Unconditionally deletes an {@code IN_PROGRESS} record (ignoring fence token) so a stuck request can be
     * retried immediately.
     */
    public boolean forceUnlock(IdempotencyKey key) {
        return store.forceUnlock(key);
    }

    /** Deletes a record regardless of status ({@code IN_PROGRESS} or {@code COMPLETED}). */
    public boolean delete(IdempotencyKey key) {
        return store.forceDelete(key);
    }

    /** Drains all expired records in bounded batches and returns the total removed. */
    public int purgeExpired() {
        int total = 0;
        int deleted;
        do {
            deleted = store.sweepExpired(sweepBatchSize);
            total += deleted;
        } while (deleted == sweepBatchSize);
        if (total > 0) {
            onSwept.accept(total);
        }
        return total;
    }
}
