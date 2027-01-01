package io.github.khopland.kvittering.micrometer;

import io.github.khopland.kvittering.ClaimResult;
import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.KvitteringObserver;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Objects;

/**
 * {@link KvitteringObserver} that records counters, wait timers, and response size summaries in a
 * Micrometer {@link MeterRegistry}.
 */
public final class MicrometerKvitteringObserver implements KvitteringObserver {

    private final Counter claims;
    private final Counter leaseTakeovers;
    private final Counter replays;
    private final Counter conflicts;
    private final Counter fingerprintMismatches;
    private final Counter completions;
    private final Counter releases;
    private final Counter fenceLosses;
    private final Counter swept;
    private final Timer waitDuration;
    private final DistributionSummary storedBodyBytes;

    public MicrometerKvitteringObserver(MeterRegistry registry) {
        Objects.requireNonNull(registry, "registry");
        this.claims = Counter.builder("kvittering.claims")
                .description("Idempotency keys newly claimed (or taken over)")
                .register(registry);
        this.leaseTakeovers = Counter.builder("kvittering.lease.takeovers")
                .description("Expired IN_PROGRESS claims taken over by another attempt")
                .register(registry);
        this.replays = Counter.builder("kvittering.replays")
                .description("Duplicate requests served from stored receipts")
                .register(registry);
        this.conflicts = Counter.builder("kvittering.conflicts")
                .description("Concurrent duplicate requests rejected with conflict")
                .register(registry);
        this.fingerprintMismatches = Counter.builder("kvittering.fingerprint.mismatches")
                .description("Requests rejected because Idempotency-Key was reused with a different payload")
                .register(registry);
        this.completions = Counter.builder("kvittering.completions")
                .description("Idempotency receipts persisted as COMPLETED")
                .register(registry);
        this.releases = Counter.builder("kvittering.releases")
                .description("IN_PROGRESS claims released after retryable failure")
                .register(registry);
        this.fenceLosses = Counter.builder("kvittering.fence.lost")
                .description("Completions rejected because another node took over the lease")
                .register(registry);
        this.swept = Counter.builder("kvittering.swept")
                .description("Expired COMPLETED records deleted by the sweeper")
                .register(registry);
        this.waitDuration = Timer.builder("kvittering.wait.duration")
                .description("Time spent parked in OnConcurrent.WAIT")
                .register(registry);
        this.storedBodyBytes = DistributionSummary.builder("kvittering.response.bytes")
                .baseUnit("bytes")
                .description("Uncompressed size of stored idempotency response bodies")
                .register(registry);
    }

    @Override
    public void onClaimed(IdempotencyKey key, int attempt) {
        claims.increment();
        if (attempt > 1) {
            leaseTakeovers.increment();
        }
    }

    @Override
    public void onReplayed(IdempotencyKey key) {
        replays.increment();
    }

    @Override
    public void onConflict(IdempotencyKey key) {
        conflicts.increment();
    }

    @Override
    public void onFingerprintMismatch(IdempotencyKey key) {
        fingerprintMismatches.increment();
    }

    @Override
    public void onWaitCompleted(IdempotencyKey key, Duration waited, ClaimResult outcome) {
        waitDuration.record(waited);
    }

    @Override
    public void onCompleted(IdempotencyKey key, int httpStatus, int bodyBytes) {
        completions.increment();
        storedBodyBytes.record(bodyBytes);
    }

    @Override
    public void onReleased(IdempotencyKey key) {
        releases.increment();
    }

    @Override
    public void onFenceLost(IdempotencyKey key) {
        fenceLosses.increment();
    }

    @Override
    public void onSwept(int deletedCount) {
        if (deletedCount > 0) {
            swept.increment(deletedCount);
        }
    }
}
