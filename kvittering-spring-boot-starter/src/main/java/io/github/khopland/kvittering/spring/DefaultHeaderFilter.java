package io.github.khopland.kvittering.spring;

import java.util.Locale;
import java.util.Set;

/**
 * Default {@link HeaderFilter}: strips hop-by-hop, transport, CORS, Vary, credential, and per-response
 * signed headers (such as {@code Set-Cookie}, {@code Authorization}, {@code Date}, {@code Content-Length},
 * {@code Access-Control-*}, {@code Vary}, and Budstikke's {@code Live-Token}).
 */
public final class DefaultHeaderFilter implements HeaderFilter {

    private static final Set<String> EXCLUDED = Set.of(
            "authorization",
            "connection",
            "content-length",
            "content-type",
            "date",
            "idempotency-replayed",
            "keep-alive",
            "live-token",
            "proxy-authenticate",
            "proxy-authorization",
            "set-cookie",
            "te",
            "trailer",
            "transfer-encoding",
            "upgrade",
            "vary",
            "www-authenticate");

    @Override
    public boolean shouldStore(String headerName) {
        if (headerName.isBlank()) {
            return false;
        }
        String lower = headerName.toLowerCase(Locale.ROOT);
        if (lower.startsWith("access-control-")) {
            return false;
        }
        return !EXCLUDED.contains(lower);
    }
}
