package io.github.khopland.kvittering;

/** Thrown when an {@code Idempotency-Key} is reused for a request with a different fingerprint (HTTP 422). */
public final class FingerprintMismatchException extends KvitteringException {

    private final IdempotencyKey key;

    public FingerprintMismatchException(IdempotencyKey key) {
        super("Idempotency-Key '" + key.key() + "' was already used with a different request payload or parameters");
        this.key = key;
    }

    public IdempotencyKey key() {
        return key;
    }
}
