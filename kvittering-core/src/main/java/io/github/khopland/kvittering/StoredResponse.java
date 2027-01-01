package io.github.khopland.kvittering;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Immutable HTTP response captured on completion and replayed for subsequent duplicate requests.
 */
public final class StoredResponse {

    private final int status;
    private final @Nullable String contentType;
    private final List<StoredHeader> headers;
    private final byte[] body;

    public StoredResponse(int status, @Nullable String contentType, List<StoredHeader> headers, byte[] body) {
        if (status < 100 || status > 599) {
            throw new IllegalArgumentException("HTTP status out of range: " + status);
        }
        Objects.requireNonNull(headers, "headers");
        Objects.requireNonNull(body, "body");
        this.status = status;
        this.contentType = contentType;
        this.headers = List.copyOf(headers);
        this.body = body.clone();
    }

    public static StoredResponse okJson(String json) {
        Objects.requireNonNull(json, "json");
        return new StoredResponse(200, "application/json", List.of(), json.getBytes(StandardCharsets.UTF_8));
    }

    public static StoredResponse of(int status, @Nullable String contentType, byte[] body) {
        return new StoredResponse(status, contentType, List.of(), body);
    }

    public int status() {
        return status;
    }

    public @Nullable String contentType() {
        return contentType;
    }

    public List<StoredHeader> headers() {
        return headers;
    }

    public byte[] body() {
        return body.clone();
    }

    public int bodyLength() {
        return body.length;
    }

    @Override
    public boolean equals(@Nullable Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof StoredResponse that)) {
            return false;
        }
        return status == that.status
                && Objects.equals(contentType, that.contentType)
                && headers.equals(that.headers)
                && Arrays.equals(body, that.body);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(status, contentType, headers);
        result = 31 * result + Arrays.hashCode(body);
        return result;
    }

    @Override
    public String toString() {
        return "StoredResponse[status=" + status
                + ", contentType=" + contentType
                + ", headers=" + headers.size()
                + ", bodyBytes=" + body.length + "]";
    }
}
