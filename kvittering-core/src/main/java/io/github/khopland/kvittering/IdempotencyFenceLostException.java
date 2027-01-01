package io.github.khopland.kvittering;

import java.util.UUID;

/**
 * Thrown when a caller tries to complete an idempotency record whose lease/fence was taken over by another node.
 *
 * <p>In {@link IdempotencyMode#TRANSACTIONAL} mode, throwing this inside the database transaction causes the
 * transaction to roll back so domain writes from a stale node are never committed.
 */
public final class IdempotencyFenceLostException extends KvitteringException {

    private final IdempotencyKey key;
    private final UUID fenceToken;

    public IdempotencyFenceLostException(IdempotencyKey key, UUID fenceToken) {
        super("Lost idempotency fence for key '" + key.key() + "' (token=" + fenceToken + ")");
        this.key = key;
        this.fenceToken = fenceToken;
    }

    public IdempotencyKey key() {
        return key;
    }

    public UUID fenceToken() {
        return fenceToken;
    }
}
