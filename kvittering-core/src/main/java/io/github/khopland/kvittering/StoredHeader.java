package io.github.khopland.kvittering;

import java.util.Objects;

/** A single HTTP header name/value pair stored with a completed response. */
public record StoredHeader(String name, String value) {
    public StoredHeader {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(value, "value");
        if (name.isBlank()) {
            throw new IllegalArgumentException("Header name must not be blank");
        }
    }
}
