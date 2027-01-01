package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.KvitteringException;

/** Thrown when an incoming request body exceeds {@code kvittering.max-request-body-bytes} (HTTP 413). */
public final class RequestBodyTooLargeException extends KvitteringException {

    private final int maxBytes;

    public RequestBodyTooLargeException(int maxBytes) {
        super("Request body exceeds maximum idempotency fingerprinting limit of " + maxBytes + " bytes");
        this.maxBytes = maxBytes;
    }

    public int maxBytes() {
        return maxBytes;
    }
}
