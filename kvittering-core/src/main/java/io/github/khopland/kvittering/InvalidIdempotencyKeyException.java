package io.github.khopland.kvittering;

/** Thrown when the {@code Idempotency-Key} header is missing (when required) or malformed. */
public final class InvalidIdempotencyKeyException extends KvitteringException {
    public InvalidIdempotencyKeyException(String message) {
        super(message);
    }
}
