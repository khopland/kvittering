package io.github.khopland.kvittering;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

final class BodyCodec {

    static final String IDENTITY = "IDENTITY";
    static final String GZIP = "GZIP";

    static final class EncodedBody {
        final byte[] bytes;
        final String encoding;

        EncodedBody(byte[] bytes, String encoding) {
            this.bytes = bytes;
            this.encoding = encoding;
        }
    }

    private BodyCodec() {}

    static EncodedBody encode(byte[] raw, int compressionThresholdBytes) {
        if (compressionThresholdBytes <= 0 || raw.length < compressionThresholdBytes) {
            return new EncodedBody(raw, IDENTITY);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(raw.length, 4096));
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(raw);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to GZIP response body", e);
        }
        byte[] compressed = out.toByteArray();
        if (compressed.length >= raw.length) {
            return new EncodedBody(raw, IDENTITY);
        }
        return new EncodedBody(compressed, GZIP);
    }

    static byte[] decode(byte[] stored, String encoding) {
        return switch (encoding) {
            case IDENTITY -> stored;
            case GZIP -> gunzip(stored);
            default -> throw new IllegalStateException("Unknown body_encoding: " + encoding);
        };
    }

    private static byte[] gunzip(byte[] compressed) {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            return gzip.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to decompress stored GZIP response body", e);
        }
    }
}
