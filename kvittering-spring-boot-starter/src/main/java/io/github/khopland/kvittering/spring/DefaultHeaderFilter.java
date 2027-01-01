package io.github.khopland.kvittering.spring;

import java.util.Locale;
import java.util.Set;

/**
 * Default {@link HeaderFilter}: strips hop-by-hop, transport, credential, and per-response signed headers
 * (such as {@code Set-Cookie}, {@code Authorization}, {@code Date}, {@code Content-Length}, and Budstikke's
 * {@code Live-Token}). {@code Content-Type} is stored in its dedicated column and excluded from the header list.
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
            "www-authenticate");

    @Override
    public boolean shouldStore(String headerName) {
        if (headerName.isBlank()) {
            return false;
        }
        return !EXCLUDED.contains(headerName.toLowerCase(Locale.ROOT));
    }
}
