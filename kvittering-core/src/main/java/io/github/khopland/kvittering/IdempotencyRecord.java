package io.github.khopland.kvittering;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Read-only snapshot of a stored idempotency record, returned by {@link KvitteringAdmin#inspect(IdempotencyKey)}. */
public record IdempotencyRecord(
        IdempotencyKey key,
        Status status,
        UUID fenceToken,
        int attempt,
        RequestFingerprint requestFingerprint,
        @Nullable StoredResponse response,
        Instant createdAt,
        Instant startedAt,
        @Nullable Instant leaseUntil,
        @Nullable Instant completedAt,
        Instant expiresAt) {

    public enum Status {
        IN_PROGRESS,
        COMPLETED
    }

    public IdempotencyRecord {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(fenceToken, "fenceToken");
        Objects.requireNonNull(requestFingerprint, "requestFingerprint");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(startedAt, "startedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }
}
