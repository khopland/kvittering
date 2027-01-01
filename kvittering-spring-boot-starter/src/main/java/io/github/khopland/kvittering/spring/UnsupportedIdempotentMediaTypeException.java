package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.KvitteringException;

/** Thrown when an {@link Idempotent} endpoint receives an unsupported content type such as form or multipart (HTTP 415). */
public final class UnsupportedIdempotentMediaTypeException extends KvitteringException {
    public UnsupportedIdempotentMediaTypeException(String contentType) {
        super("@Idempotent does not support Content-Type '" + contentType + "' (form and multipart bodies cannot be safely fingerprinted)");
    }
}
