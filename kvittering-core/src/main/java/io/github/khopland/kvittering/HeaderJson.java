package io.github.khopland.kvittering;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Dependency-free JSON encoder/decoder for {@link StoredHeader} lists stored as Postgres {@code JSONB}
 * arrays of two-element string arrays: {@code [["Location","/orders/1"],["ETag","\"v1\""]]}.
 */
final class HeaderJson {

    private HeaderJson() {}

    static String encode(List<StoredHeader> headers) {
        if (headers.isEmpty()) {
            return "[]";
        }
        StringBuilder sb = new StringBuilder(headers.size() * 32);
        sb.append('[');
        for (int i = 0; i < headers.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            StoredHeader header = headers.get(i);
            sb.append('[');
            appendJsonString(sb, header.name());
            sb.append(',');
            appendJsonString(sb, header.value());
            sb.append(']');
        }
        sb.append(']');
        return sb.toString();
    }

    static List<StoredHeader> decode(@Nullable String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        Parser parser = new Parser(json);
        return parser.parseHeaders();
    }

    private static void appendJsonString(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static final class Parser {
        private final String input;
        private int pos;

        Parser(String input) {
            this.input = input;
        }

        List<StoredHeader> parseHeaders() {
            skipWhitespace();
            expect('[');
            skipWhitespace();
            if (peek(']')) {
                pos++;
                return List.of();
            }
            List<StoredHeader> result = new ArrayList<>();
            while (true) {
                skipWhitespace();
                expect('[');
                skipWhitespace();
                String name = parseString();
                skipWhitespace();
                expect(',');
                skipWhitespace();
                String value = parseString();
                skipWhitespace();
                expect(']');
                result.add(new StoredHeader(name, value));
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                } else {
                    expect(']');
                    break;
                }
            }
            return List.copyOf(result);
        }

        private String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= input.length()) {
                        throw new IllegalStateException("Unterminated escape in stored headers JSON");
                    }
                    char esc = input.charAt(pos++);
                    switch (esc) {
                        case '"' -> sb.append('"');
                        case '\\' -> sb.append('\\');
                        case '/' -> sb.append('/');
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > input.length()) {
                                throw new IllegalStateException("Invalid unicode escape in stored headers JSON");
                            }
                            int codePoint = Integer.parseInt(input.substring(pos, pos + 4), 16);
                            sb.append((char) codePoint);
                            pos += 4;
                        }
                        default -> throw new IllegalStateException("Unknown escape in stored headers JSON: \\" + esc);
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalStateException("Unterminated string in stored headers JSON");
        }

        private void skipWhitespace() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) {
                pos++;
            }
        }

        private boolean peek(char expected) {
            return pos < input.length() && input.charAt(pos) == expected;
        }

        private void expect(char expected) {
            if (pos >= input.length() || input.charAt(pos) != expected) {
                throw new IllegalStateException(
                        "Expected '" + expected + "' at position " + pos + " in stored headers JSON");
            }
            pos++;
        }
    }
}
