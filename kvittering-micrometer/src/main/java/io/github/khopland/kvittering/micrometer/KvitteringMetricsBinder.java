package io.github.khopland.kvittering.micrometer;

import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.KvitteringHealth;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Registers cached gauges for {@code kvittering.in_progress} and {@code kvittering.expired_in_progress}
 * so frequent Prometheus scrapes do not issue redundant {@code COUNT(*)} queries.
 */
public final class KvitteringMetricsBinder implements MeterBinder {

    private static final Duration DEFAULT_CACHE_TTL = Duration.ofSeconds(10);

    private final Kvittering kvittering;
    private final long cacheTtlNanos;
    private final AtomicReference<CachedSnapshot> cache = new AtomicReference<>();

    private record CachedSnapshot(KvitteringHealth health, long capturedAtNanos) {}

    public KvitteringMetricsBinder(Kvittering kvittering) {
        this(kvittering, DEFAULT_CACHE_TTL);
    }

    public KvitteringMetricsBinder(Kvittering kvittering, Duration cacheTtl) {
        this.kvittering = Objects.requireNonNull(kvittering, "kvittering");
        Objects.requireNonNull(cacheTtl, "cacheTtl");
        if (cacheTtl.isNegative()) {
            throw new IllegalArgumentException("cacheTtl must not be negative");
        }
        this.cacheTtlNanos = cacheTtl.toNanos();
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        Objects.requireNonNull(registry, "registry");
        Gauge.builder("kvittering.in_progress", this, binder -> Math.max(0L, binder.snapshot().inProgress()))
                .description("Current number of IN_PROGRESS idempotency claims")
                .register(registry);
        Gauge.builder(
                        "kvittering.expired_in_progress",
                        this,
                        binder -> Math.max(0L, binder.snapshot().expiredInProgress()))
                .description("Number of IN_PROGRESS claims whose lease has expired")
                .register(registry);
    }

    private KvitteringHealth snapshot() {
        long now = System.nanoTime();
        CachedSnapshot current = cache.get();
        if (current != null && (now - current.capturedAtNanos()) < cacheTtlNanos) {
            return current.health();
        }
        KvitteringHealth fresh = kvittering.health();
        cache.set(new CachedSnapshot(fresh, now));
        return fresh;
    }
}
