package io.github.khopland.kvittering;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

final class SqlLoader {

    private SqlLoader() {}

    static String load(String resourcePath, String schema) {
        String validSchema = KvitteringSchema.requireValidSchema(schema);
        String fullPath = "/io/github/khopland/kvittering/" + resourcePath;
        try (InputStream in = SqlLoader.class.getResourceAsStream(fullPath)) {
            if (in == null) {
                throw new IllegalStateException("Missing SQL resource on classpath: " + fullPath);
            }
            String template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return template.replace("{{schema}}", validSchema);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read SQL resource: " + fullPath, e);
        }
    }
}
