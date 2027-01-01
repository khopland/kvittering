package io.github.khopland.kvittering.spring;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.khopland.kvittering.ClaimResult;
import io.github.khopland.kvittering.IdempotencyFenceLostException;
import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.RequestFingerprint;
import io.github.khopland.kvittering.StoredResponse;
import io.github.khopland.kvittering.micrometer.KvitteringMetricsBinder;
import io.github.khopland.kvittering.micrometer.MicrometerKvitteringObserver;
import io.github.khopland.kvittering.test.MutableClock;
import io.github.khopland.kvittering.test.TestDatabase;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import org.junit.jupiter.api.Test;

class KvitteringMicrometerTest {

    @Test
    void recordsCountersSummariesAndGaugesAcrossLifecycle() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        MutableClock clock = MutableClock.fixedUtc();
        MicrometerKvitteringObserver observer = new MicrometerKvitteringObserver(registry);

        try (TestDatabase db = TestDatabase.create();
                Kvittering kv = Kvittering.builder(db.dataSource())
                        .clock(clock)
                        .autoMigrate(false)
                        .sweepInterval(Duration.ZERO)
                        .observer(observer)
                        .build()) {
            kv.start();
            new KvitteringMetricsBinder(kv, Duration.ZERO).bindTo(registry);

            IdempotencyKey k1 = IdempotencyKey.of("scope", "m-1");
            IdempotencyKey k2 = IdempotencyKey.of("scope", "m-2");
            RequestFingerprint fp1 = RequestFingerprint.ofPayload("one");
            RequestFingerprint fp2 = RequestFingerprint.ofPayload("two");

            // Claim, conflict, fingerprint mismatch, complete, replay
            ClaimResult.Claimed c1 = (ClaimResult.Claimed) kv.claim(k1, fp1, Duration.ofSeconds(30), Duration.ofMinutes(5));
            assertThat(registry.get("kvittering.in_progress").gauge().value()).isEqualTo(1.0);
            assertThat(kv.claim(k1, fp1)).isInstanceOf(ClaimResult.InProgress.class);
            assertThat(kv.claim(k1, fp2)).isInstanceOf(ClaimResult.FingerprintMismatch.class);
            kv.complete(k1, c1.fenceToken(), StoredResponse.okJson("{\"ok\":true}"), Duration.ofMinutes(5));
            assertThat(kv.claim(k1, fp1)).isInstanceOf(ClaimResult.Completed.class);

            // Lease takeover + fence loss + release
            ClaimResult.Claimed c2a = (ClaimResult.Claimed) kv.claim(k2, fp1, Duration.ofSeconds(10), Duration.ofMinutes(5));
            clock.advance(Duration.ofSeconds(15));
            assertThat(registry.get("kvittering.expired_in_progress").gauge().value()).isEqualTo(1.0);
            ClaimResult.Claimed c2b = (ClaimResult.Claimed) kv.claim(k2, fp1, Duration.ofSeconds(10), Duration.ofMinutes(5));
            assertThatThrownBy(() -> kv.complete(k2, c2a.fenceToken(), StoredResponse.okJson("{}"), Duration.ofMinutes(5)))
                    .isInstanceOf(IdempotencyFenceLostException.class);
            assertThat(kv.release(k2, c2b.fenceToken())).isTrue();

            // Sweep expired k1
            clock.advance(Duration.ofMinutes(10));
            assertThat(kv.sweepExpired(100)).isEqualTo(1);

            assertThat(registry.get("kvittering.claims").counter().count()).isEqualTo(3.0);
            assertThat(registry.get("kvittering.lease.takeovers").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("kvittering.replays").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("kvittering.conflicts").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("kvittering.fingerprint.mismatches").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("kvittering.completions").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("kvittering.releases").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("kvittering.fence.lost").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("kvittering.swept").counter().count()).isEqualTo(1.0);
            assertThat(registry.get("kvittering.response.bytes").summary().totalAmount()).isEqualTo(11.0);
        }
    }
}
