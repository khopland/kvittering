package io.github.khopland.kvittering;

/** Thrown when a response body exceeds {@code maxResponseBodyBytes}. */
public final class ResponseTooLargeException extends KvitteringException {

    private final int actualBytes;
    private final int maxBytes;

    public ResponseTooLargeException(int actualBytes, int maxBytes) {
        super("Response body of " + actualBytes + " bytes exceeds maximum idempotency storage limit of " + maxBytes + " bytes");
        this.actualBytes = actualBytes;
        this.maxBytes = maxBytes;
    }

    public int actualBytes() {
        return actualBytes;
    }

    public int maxBytes() {
        return maxBytes;
    }
}
