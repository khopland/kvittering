package io.github.khopland.kvittering;

import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Uniquely identifies an idempotent operation within a {@code scope} (such as principal + HTTP method + route).
 */
public record IdempotencyKey(String scope, String key) {

    public static final int MAX_SCOPE_LENGTH = 512;
    public static final int MAX_KEY_LENGTH = 255;

    public IdempotencyKey {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(key, "key");
        if (scope.isBlank()) {
            throw new IllegalArgumentException("scope must not be blank");
        }
        if (scope.length() > MAX_SCOPE_LENGTH) {
            throw new IllegalArgumentException("scope length exceeds " + MAX_SCOPE_LENGTH);
        }
        validateKey(key);
    }

    public static IdempotencyKey of(String scope, String key) {
        return new IdempotencyKey(scope, key);
    }

    /**
     * Parses a raw {@code Idempotency-Key} HTTP header value.
     *
     * <p>Accepts both plain tokens (e.g. {@code 8e03978e-40d5-43e8-bc93-6894a57f9324}) and RFC 8941
     * structured-field quoted strings (e.g. {@code "8e03978e-40d5-43e8-bc93-6894a57f9324"}) per the IETF
     * Idempotency-Key draft.
     */
    public static String parseHeader(@Nullable String rawHeader) {
        if (rawHeader == null) {
            throw new InvalidIdempotencyKeyException("Idempotency-Key header is missing");
        }
        String trimmed = rawHeader.trim();
        if (trimmed.isEmpty()) {
            throw new InvalidIdempotencyKeyException("Idempotency-Key header must not be blank");
        }
        String parsed;
        if (trimmed.length() >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            parsed = unquoteStructuredString(trimmed);
        } else {
            parsed = trimmed;
        }
        validateKey(parsed);
        return parsed;
    }

    private static String unquoteStructuredString(String quoted) {
        StringBuilder sb = new StringBuilder(quoted.length() - 2);
        for (int i = 1; i < quoted.length() - 1; i++) {
            char c = quoted.charAt(i);
            if (c == '\\') {
                if (i + 1 >= quoted.length() - 1) {
                    throw new InvalidIdempotencyKeyException("Invalid escape sequence in Idempotency-Key header");
                }
                char next = quoted.charAt(++i);
                if (next != '\\' && next != '"') {
                    throw new InvalidIdempotencyKeyException("Invalid escape sequence in Idempotency-Key header");
                }
                sb.append(next);
            } else if (c == '"') {
                throw new InvalidIdempotencyKeyException("Unescaped quote in Idempotency-Key header");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static void validateKey(String key) {
        if (key.isBlank()) {
            throw new InvalidIdempotencyKeyException("Idempotency-Key must not be blank");
        }
        if (key.length() > MAX_KEY_LENGTH) {
            throw new InvalidIdempotencyKeyException("Idempotency-Key length exceeds " + MAX_KEY_LENGTH + " characters");
        }
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (c < 0x20 || c == 0x7F) {
                throw new InvalidIdempotencyKeyException("Idempotency-Key must not contain control characters");
            }
        }
    }
}
