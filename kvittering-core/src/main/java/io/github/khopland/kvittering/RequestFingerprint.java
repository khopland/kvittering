package io.github.khopland.kvittering;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Immutable SHA-256 fingerprint of an incoming request, used to detect accidental reuse of an
 * {@code Idempotency-Key} with different parameters or payload.
 */
public final class RequestFingerprint {

    private static final int SHA256_BYTES = 32;
    private static final HexFormat HEX = HexFormat.of();

    private final byte[] bytes;

    private RequestFingerprint(byte[] bytes) {
        if (bytes.length != SHA256_BYTES) {
            throw new IllegalArgumentException("Expected " + SHA256_BYTES + " SHA-256 bytes, got " + bytes.length);
        }
        this.bytes = bytes;
    }

    public static RequestFingerprint ofBytes(byte[] sha256Bytes) {
        Objects.requireNonNull(sha256Bytes, "sha256Bytes");
        return new RequestFingerprint(sha256Bytes.clone());
    }

    public static RequestFingerprint ofPayload(byte[] payload) {
        Objects.requireNonNull(payload, "payload");
        return builder().body(payload).build();
    }

    public static RequestFingerprint ofPayload(String payload) {
        Objects.requireNonNull(payload, "payload");
        return ofPayload(payload.getBytes(StandardCharsets.UTF_8));
    }

    public static Builder builder() {
        return new Builder();
    }

    public byte[] toBytes() {
        return bytes.clone();
    }

    public String hex() {
        return HEX.formatHex(bytes);
    }

    public boolean matches(byte[] other) {
        Objects.requireNonNull(other, "other");
        return MessageDigest.isEqual(this.bytes, other);
    }

    public boolean matches(RequestFingerprint other) {
        Objects.requireNonNull(other, "other");
        return MessageDigest.isEqual(this.bytes, other.bytes);
    }

    @Override
    public boolean equals(@Nullable Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof RequestFingerprint other)) {
            return false;
        }
        return MessageDigest.isEqual(this.bytes, other.bytes);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(bytes);
    }

    @Override
    public String toString() {
        return "RequestFingerprint[" + hex() + "]";
    }

    public static final class Builder {
        private final MessageDigest digest;

        private Builder() {
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is unavailable", e);
            }
        }

        public Builder part(String label, @Nullable String value) {
            Objects.requireNonNull(label, "label");
            updateLengthPrefixed(label.getBytes(StandardCharsets.UTF_8));
            if (value == null) {
                digest.update((byte) 0);
            } else {
                digest.update((byte) 1);
                updateLengthPrefixed(value.getBytes(StandardCharsets.UTF_8));
            }
            return this;
        }

        public Builder method(String method) {
            return part("method", method);
        }

        public Builder path(String path) {
            return part("path", path);
        }

        public Builder query(@Nullable String query) {
            return part("query", query);
        }

        public Builder headers(List<StoredHeader> headers) {
            Objects.requireNonNull(headers, "headers");
            for (StoredHeader header : headers) {
                part("h:" + header.name(), header.value());
            }
            return this;
        }

        public Builder body(byte[] body) {
            Objects.requireNonNull(body, "body");
            updateLengthPrefixed("body".getBytes(StandardCharsets.UTF_8));
            updateLengthPrefixed(body);
            return this;
        }

        public RequestFingerprint build() {
            return new RequestFingerprint(digest.digest());
        }

        private void updateLengthPrefixed(byte[] data) {
            int len = data.length;
            digest.update((byte) (len >>> 24));
            digest.update((byte) (len >>> 16));
            digest.update((byte) (len >>> 8));
            digest.update((byte) len);
            digest.update(data);
        }
    }
}
