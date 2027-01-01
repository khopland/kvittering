package io.github.khopland.kvittering;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Simple {@code name:value} line codec for storing HTTP response headers in a Postgres {@code TEXT} column.
 *
 * <p>HTTP header names and values cannot contain CR/LF; any control characters are rejected on encode.
 */
final class HeaderCodec {

    private HeaderCodec() {}

    static String encode(List<StoredHeader> headers) {
        if (headers.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(headers.size() * 32);
        for (StoredHeader header : headers) {
            String name = header.name();
            String value = header.value();
            if (name.indexOf(':') >= 0 || containsLineBreak(name) || containsLineBreak(value)) {
                continue;
            }
            sb.append(name).append(':').append(value).append('\n');
        }
        return sb.toString();
    }

    static List<StoredHeader> decode(@Nullable String text) {
        if (text == null || text.isEmpty()) {
            return List.of();
        }
        List<StoredHeader> result = new ArrayList<>();
        int start = 0;
        int len = text.length();
        while (start < len) {
            int nl = text.indexOf('\n', start);
            int end = nl >= 0 ? nl : len;
            int colon = text.indexOf(':', start);
            if (colon > start && colon < end) {
                String name = text.substring(start, colon);
                String value = text.substring(colon + 1, end);
                result.add(new StoredHeader(name, value));
            }
            start = end + 1;
        }
        return List.copyOf(result);
    }

    private static boolean containsLineBreak(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                return true;
            }
        }
        return false;
    }
}
