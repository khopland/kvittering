package io.github.khopland.kvittering.spring;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/** Serializes controller return values to HTTP response bytes inside a transactional commit boundary. */
public interface ResponseBodySerializer {

    final class SerializedBody {
        private final @Nullable String contentType;
        private final byte[] bytes;

        public SerializedBody(@Nullable String contentType, byte[] bytes) {
            this.contentType = contentType;
            this.bytes = Objects.requireNonNull(bytes, "bytes").clone();
        }

        public @Nullable String contentType() {
            return contentType;
        }

        public byte[] bytes() {
            return bytes.clone();
        }
    }

    SerializedBody serialize(@Nullable Object body, @Nullable String explicitContentType);
}
