package io.github.khopland.kvittering.spring;

import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import org.jspecify.annotations.Nullable;

/**
 * Lazily caches the incoming HTTP request body up to {@code maxBytes} so Kvittering can compute an exact
 * SHA-256 fingerprint before Spring MVC deserializes {@code @RequestBody}.
 */
final class BoundedCachingRequestWrapper extends HttpServletRequestWrapper {

    private final int maxBytes;
    private byte @Nullable [] cachedBody;

    BoundedCachingRequestWrapper(HttpServletRequest request, int maxBytes) {
        super(request);
        this.maxBytes = maxBytes;
    }

    byte[] cachedBody() throws IOException {
        if (cachedBody != null) {
            return cachedBody;
        }
        long declaredLength = getContentLengthLong();
        if (declaredLength > maxBytes) {
            throw new RequestBodyTooLargeException(maxBytes);
        }
        ServletInputStream raw = super.getInputStream();
        int initialCapacity = declaredLength > 0 ? (int) Math.min(declaredLength, 8192) : 256;
        ByteArrayOutputStream out = new ByteArrayOutputStream(initialCapacity);
        byte[] buffer = new byte[4096];
        int total = 0;
        int read;
        while ((read = raw.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new RequestBodyTooLargeException(maxBytes);
            }
            out.write(buffer, 0, read);
        }
        this.cachedBody = out.toByteArray();
        return this.cachedBody;
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
        byte[] body = cachedBody();
        ByteArrayInputStream in = new ByteArrayInputStream(body);
        return new ServletInputStream() {
            @Override
            public boolean isFinished() {
                return in.available() == 0;
            }

            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setReadListener(ReadListener readListener) {
                throw new UnsupportedOperationException("Async ReadListener is not supported");
            }

            @Override
            public int read() {
                return in.read();
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return in.read(b, off, len);
            }
        };
    }

    @Override
    public BufferedReader getReader() throws IOException {
        String encoding = getCharacterEncoding();
        Charset charset = encoding != null ? Charset.forName(encoding) : StandardCharsets.UTF_8;
        return new BufferedReader(new InputStreamReader(getInputStream(), charset));
    }
}
