package io.github.khopland.kvittering;

import java.time.Instant;
import org.jspecify.annotations.Nullable;

/** Thrown when a concurrent request with the same key is still running (HTTP 409). */
public final class IdempotencyConflictException extends KvitteringException {

    private final IdempotencyKey key;
    private final @Nullable Instant leaseUntil;

    public IdempotencyConflictException(IdempotencyKey key, @Nullable Instant leaseUntil) {
        super("A request with Idempotency-Key '" + key.key() + "' is currently in progress");
        this.key = key;
        this.leaseUntil = leaseUntil;
    }

    public IdempotencyKey key() {
        return key;
    }

    public @Nullable Instant leaseUntil() {
        return leaseUntil;
    }
}
