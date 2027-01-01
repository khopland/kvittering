package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.KvitteringException;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;
import org.springframework.http.MediaType;
import tools.jackson.databind.ObjectMapper;

/** Default {@link ResponseBodySerializer} handling {@code null}, {@code byte[]}, {@code String}, and JSON via Jackson 3. */
final class DefaultResponseBodySerializer implements ResponseBodySerializer {

    private final @Nullable ObjectMapper objectMapper;

    DefaultResponseBodySerializer(@Nullable ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public SerializedBody serialize(@Nullable Object body, @Nullable String explicitContentType) {
        if (body == null) {
            return new SerializedBody(explicitContentType, new byte[0]);
        }
        if (body instanceof byte[] bytes) {
            String ct = explicitContentType != null ? explicitContentType : MediaType.APPLICATION_OCTET_STREAM_VALUE;
            return new SerializedBody(ct, bytes);
        }
        if (body instanceof CharSequence cs) {
            String ct = explicitContentType != null ? explicitContentType : "text/plain;charset=UTF-8";
            return new SerializedBody(ct, cs.toString().getBytes(StandardCharsets.UTF_8));
        }
        if (objectMapper == null) {
            throw new KvitteringException(
                    "Cannot serialize response body of type "
                            + body.getClass().getName()
                            + " without a Jackson ObjectMapper bean (or use IdempotencyMode.NON_TRANSACTIONAL)");
        }
        byte[] json = objectMapper.writeValueAsBytes(body);
        String ct = explicitContentType != null ? explicitContentType : MediaType.APPLICATION_JSON_VALUE;
        return new SerializedBody(ct, json);
    }
}
