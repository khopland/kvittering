package io.github.khopland.kvittering;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import org.jspecify.annotations.Nullable;

/**
 * Uniquely identifies an idempotent operation within a {@code scope} (such as principal + HTTP method + route).
 */
public record IdempotencyKey(String scope, String key) {

    public static final int MAX_SCOPE_LENGTH = 512;
    public static final int MAX_KEY_LENGTH = 255;

    private static final int HASH_PREFIX_LENGTH = 440;
    private static final HexFormat HEX = HexFormat.of();

    public IdempotencyKey {
        Objects.requireNonNull(scope, "scope");
        Objects.requireNonNull(key, "key");
        if (scope.isBlank()) {
            throw new IllegalArgumentException("scope must not be blank");
        }
        if (scope.length() > MAX_SCOPE_LENGTH) {
            scope = shortenScope(scope);
        }
        validateKey(key);
    }

    public static IdempotencyKey of(String scope, String key) {
        return new IdempotencyKey(scope, key);
    }

    /**
     * Parses a raw {@code Idempotency-Key} HTTP header value.
     *
     * <p>Accepts either a plain visible-ASCII token ({@code 0x21..0x7E}, no quotes) or a complete RFC 8941
     * structured-field quoted string (e.g. {@code "8e03978e-40d5-43e8-bc93-6894a57f9324"}). Rejects partial
     * quotes, RFC 8941 parameters (such as {@code "abc";a=1}), non-ASCII characters, and control characters.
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
        if (trimmed.charAt(0) == '"') {
            parsed = parseStructuredString(trimmed);
        } else {
            validatePlainToken(trimmed);
            parsed = trimmed;
        }
        validateKey(parsed);
        return parsed;
    }

    private static String parseStructuredString(String quoted) {
        if (quoted.length() < 2 || quoted.charAt(quoted.length() - 1) != '"') {
            throw new InvalidIdempotencyKeyException("Malformed quoted Idempotency-Key header");
        }
        StringBuilder sb = new StringBuilder(quoted.length() - 2);
        for (int i = 1; i < quoted.length() - 1; i++) {
            char c = quoted.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                throw new InvalidIdempotencyKeyException("Idempotency-Key must contain only printable ASCII characters");
            }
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
                throw new InvalidIdempotencyKeyException("Unexpected quote in Idempotency-Key header");
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static void validatePlainToken(String token) {
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c < 0x21 || c > 0x7E || c == '"') {
                throw new InvalidIdempotencyKeyException(
                        "Unquoted Idempotency-Key must contain only visible ASCII characters without spaces or quotes");
            }
        }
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
            if (c < 0x20 || c > 0x7E) {
                throw new InvalidIdempotencyKeyException("Idempotency-Key must contain only printable ASCII characters");
            }
        }
    }

    private static String shortenScope(String scope) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(scope.getBytes(StandardCharsets.UTF_8));
            return scope.substring(0, HASH_PREFIX_LENGTH) + "#" + HEX.formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }
}
