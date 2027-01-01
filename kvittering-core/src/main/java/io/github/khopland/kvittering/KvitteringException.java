package io.github.khopland.kvittering;

import org.jspecify.annotations.Nullable;

/** Base runtime exception for Kvittering errors. */
public class KvitteringException extends RuntimeException {

    public KvitteringException(String message) {
        super(message);
    }

    public KvitteringException(String message, @Nullable Throwable cause) {
        super(message, cause);
    }
}
