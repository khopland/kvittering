package io.github.khopland.kvittering;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/**
 * Callback hook for observing Kvittering lifecycle events (used by {@code kvittering-micrometer} and
 * custom application telemetry). Implementations must be thread-safe and fast.
 */
public interface KvitteringObserver {

    KvitteringObserver NOOP = new KvitteringObserver() {};

    default void onClaimed(IdempotencyKey key, int attempt) {}

    default void onReplayed(IdempotencyKey key) {}

    default void onConflict(IdempotencyKey key) {}

    default void onFingerprintMismatch(IdempotencyKey key) {}

    default void onWaitCompleted(IdempotencyKey key, Duration waited, ClaimResult outcome) {}

    default void onCompleted(IdempotencyKey key, int httpStatus, int bodyBytes) {}

    default void onReleased(IdempotencyKey key) {}

    default void onFenceLost(IdempotencyKey key) {}

    default void onSwept(int deletedCount) {}

    static KvitteringObserver composite(List<KvitteringObserver> observers) {
        Objects.requireNonNull(observers, "observers");
        List<KvitteringObserver> filtered = observers.stream()
                .filter(o -> o != null && o != NOOP)
                .toList();
        if (filtered.isEmpty()) {
            return NOOP;
        }
        if (filtered.size() == 1) {
            return filtered.get(0);
        }
        return new CompositeObserver(filtered);
    }

    final class CompositeObserver implements KvitteringObserver {
        private final List<KvitteringObserver> delegates;

        private CompositeObserver(List<KvitteringObserver> delegates) {
            this.delegates = delegates;
        }

        @Override
        public void onClaimed(IdempotencyKey key, int attempt) {
            for (KvitteringObserver d : delegates) {
                d.onClaimed(key, attempt);
            }
        }

        @Override
        public void onReplayed(IdempotencyKey key) {
            for (KvitteringObserver d : delegates) {
                d.onReplayed(key);
            }
        }

        @Override
        public void onConflict(IdempotencyKey key) {
            for (KvitteringObserver d : delegates) {
                d.onConflict(key);
            }
        }

        @Override
        public void onFingerprintMismatch(IdempotencyKey key) {
            for (KvitteringObserver d : delegates) {
                d.onFingerprintMismatch(key);
            }
        }

        @Override
        public void onWaitCompleted(IdempotencyKey key, Duration waited, ClaimResult outcome) {
            for (KvitteringObserver d : delegates) {
                d.onWaitCompleted(key, waited, outcome);
            }
        }

        @Override
        public void onCompleted(IdempotencyKey key, int httpStatus, int bodyBytes) {
            for (KvitteringObserver d : delegates) {
                d.onCompleted(key, httpStatus, bodyBytes);
            }
        }

        @Override
        public void onReleased(IdempotencyKey key) {
            for (KvitteringObserver d : delegates) {
                d.onReleased(key);
            }
        }

        @Override
        public void onFenceLost(IdempotencyKey key) {
            for (KvitteringObserver d : delegates) {
                d.onFenceLost(key);
            }
        }

        @Override
        public void onSwept(int deletedCount) {
            for (KvitteringObserver d : delegates) {
                d.onSwept(deletedCount);
            }
        }
    }
}
