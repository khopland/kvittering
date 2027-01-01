package io.github.khopland.kvittering.test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Thread-safe movable {@link Clock} for deterministic testing of leases, TTLs, and expiry sweeps without sleeping.
 */
public final class MutableClock extends Clock {

    private final AtomicReference<Instant> current;
    private final ZoneId zone;

    public MutableClock(Instant initial) {
        this(initial, ZoneOffset.UTC);
    }

    public MutableClock(Instant initial, ZoneId zone) {
        this.current = new AtomicReference<>(Objects.requireNonNull(initial, "initial"));
        this.zone = Objects.requireNonNull(zone, "zone");
    }

    public static MutableClock fixedUtc() {
        return new MutableClock(Instant.parse("2027-01-01T12:00:00Z"), ZoneOffset.UTC);
    }

    public Instant advance(Duration delta) {
        Objects.requireNonNull(delta, "delta");
        return current.updateAndGet(now -> now.plus(delta));
    }

    public void set(Instant instant) {
        current.set(Objects.requireNonNull(instant, "instant"));
    }

    @Override
    public ZoneId getZone() {
        return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
        return new MutableClock(current.get(), zone);
    }

    @Override
    public Instant instant() {
        return current.get();
    }
}
