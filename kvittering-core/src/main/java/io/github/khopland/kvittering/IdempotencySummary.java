package io.github.khopland.kvittering;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/** Lightweight metadata summary returned by {@link KvitteringAdmin} list queries (omits response bodies). */
public record IdempotencySummary(
        IdempotencyKey key,
        IdempotencyRecord.Status status,
        UUID fenceToken,
        int attempt,
        @Nullable Integer httpStatus,
        Instant createdAt,
        Instant startedAt,
        @Nullable Instant leaseUntil,
        @Nullable Instant completedAt,
        Instant expiresAt) {

    public IdempotencySummary {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(fenceToken, "fenceToken");
        Objects.requireNonNull(createdAt, "createdAt");
        Objects.requireNonNull(startedAt, "startedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }
}
