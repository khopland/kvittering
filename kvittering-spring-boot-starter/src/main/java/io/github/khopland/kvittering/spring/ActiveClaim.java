package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.IdempotencyMode;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;

/** Request-scoped state passed from {@link KvitteringHandlerInterceptor} to {@link KvitteringMethodInterceptor}. */
final class ActiveClaim {

    static final String REQUEST_ATTRIBUTE = ActiveClaim.class.getName();
    private static final ThreadLocal<@Nullable ActiveClaim> CURRENT = new ThreadLocal<>();

    private final IdempotencyKey key;
    private final UUID fenceToken;
    private final Duration ttl;
    private final IdempotencyMode mode;
    private final HttpServletResponse response;
    private final @Nullable AutoCloseable leaseHeartbeat;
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
        this.response = response;
        this.leaseHeartbeat = leaseHeartbeat;
    }

    static void bind(ActiveClaim claim) {
        CURRENT.set(claim);
    }

    static @Nullable ActiveClaim current() {
        return CURRENT.get();
    }

    static void clear() {
        CURRENT.remove();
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

    HttpServletResponse response() {
        return response;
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
}
