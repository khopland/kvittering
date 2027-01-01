package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.IdempotencyMode;
import io.github.khopland.kvittering.StoredHeader;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/** Request-attribute state shared between {@link KvitteringHandlerInterceptor} and {@link KvitteringInvocableHandlerMethod}. */
final class ActiveClaim {

    static final String REQUEST_ATTRIBUTE = ActiveClaim.class.getName();

    private final IdempotencyKey key;
    private final UUID fenceToken;
    private final Duration ttl;
    private final IdempotencyMode mode;
    private final Map<String, Integer> preExistingHeaderCounts;
    private final @Nullable AutoCloseable leaseHeartbeat;
    private final AtomicBoolean handlerInvoked = new AtomicBoolean();
    private final AtomicBoolean handled = new AtomicBoolean();

    ActiveClaim(
            IdempotencyKey key,
            UUID fenceToken,
            Duration ttl,
            IdempotencyMode mode,
            HttpServletResponse response,
            @Nullable AutoCloseable leaseHeartbeat) {
        this.key = key;
        this.fenceToken = fenceToken;
        this.ttl = ttl;
        this.mode = mode;
        this.preExistingHeaderCounts = snapshotHeaders(response);
        this.leaseHeartbeat = leaseHeartbeat;
    }

    IdempotencyKey key() {
        return key;
    }

    UUID fenceToken() {
        return fenceToken;
    }

    Duration ttl() {
        return ttl;
    }

    IdempotencyMode mode() {
        return mode;
    }

    void markHandlerInvoked() {
        handlerInvoked.set(true);
    }

    boolean wasHandlerInvoked() {
        return handlerInvoked.get();
    }

    boolean markHandled() {
        return handled.compareAndSet(false, true);
    }

    boolean isHandled() {
        return handled.get();
    }

    void stopHeartbeat() {
        AutoCloseable hb = this.leaseHeartbeat;
        if (hb != null) {
            try {
                hb.close();
            } catch (Exception ignored) {
                // Best-effort heartbeat shutdown
            }
        }
    }

    /**
     * Collects only safe headers that were added after {@code preHandle} (excluding headers already added
     * by servlet filters such as CORS or request-ID filters).
     */
    List<StoredHeader> collectAddedHeaders(HttpServletResponse response, HeaderFilter headerFilter) {
        List<StoredHeader> result = new ArrayList<>();
        for (String name : response.getHeaderNames()) {
            if (!headerFilter.shouldStore(name)) {
                continue;
            }
            int skipCount = preExistingHeaderCounts.getOrDefault(name.toLowerCase(Locale.ROOT), 0);
            Collection<String> values = response.getHeaders(name);
            int idx = 0;
            for (String value : values) {
                if (idx++ < skipCount) {
                    continue;
                }
                result.add(new StoredHeader(name, value));
            }
        }
        return result;
    }

    private static Map<String, Integer> snapshotHeaders(HttpServletResponse response) {
        Map<String, Integer> counts = new HashMap<>();
        for (String name : response.getHeaderNames()) {
            counts.put(name.toLowerCase(Locale.ROOT), response.getHeaders(name).size());
        }
        return Map.copyOf(counts);
    }
}
