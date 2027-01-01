package io.github.khopland.kvittering.test;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.khopland.kvittering.ClaimResult;
import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.IdempotencyRecord;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.KvitteringAdmin;
import io.github.khopland.kvittering.OnConcurrent;
import io.github.khopland.kvittering.RequestFingerprint;
import io.github.khopland.kvittering.StoredResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class KvitteringAdminAndHeartbeatTest {

    @RegisterExtension
    final KvitteringExtension ext = new KvitteringExtension();

    @Test
    void adminListsInspectsForceUnlocksDeletesAndPurgesExpired() throws Exception {
        Kvittering kv = ext.kvittering();
        KvitteringAdmin admin = kv.admin();

        IdempotencyKey active = IdempotencyKey.of("scope", "k-active");
        IdempotencyKey stuck = IdempotencyKey.of("scope", "k-stuck");
        IdempotencyKey done = IdempotencyKey.of("scope", "k-done");
        RequestFingerprint fp = RequestFingerprint.ofPayload("body");

        kv.claim(stuck, fp, Duration.ofSeconds(10), Duration.ofHours(1));
        ext.advanceClock(Duration.ofSeconds(15));
        kv.claim(active, fp, Duration.ofSeconds(30), Duration.ofHours(1));
        ClaimResult.Claimed doneClaim = (ClaimResult.Claimed) kv.claim(done, fp, Duration.ofSeconds(30), Duration.ofMinutes(5));
        kv.complete(done, doneClaim.fenceToken(), StoredResponse.okJson("{\"done\":true}"), Duration.ofMinutes(5));

        assertThat(admin.listInProgress(10)).extracting(r -> r.key().key())
                .containsExactly("k-stuck", "k-active");
        assertThat(admin.listExpiredInProgress(10)).extracting(r -> r.key().key())
                .containsExactly("k-stuck");
        assertThat(admin.listRecent(10)).hasSize(3);

        // Force-unlock wakes a WAIT caller and lets it claim immediately
        try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<ClaimResult> waiter = exec.submit(() -> kv.claimOrWait(
                    active, fp, Duration.ofSeconds(30), Duration.ofHours(1), OnConcurrent.WAIT, Duration.ofSeconds(5)));

            Thread.sleep(50);
            assertThat(admin.forceUnlock(active)).isTrue();
            assertThat(waiter.get(5, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
        }

        // Delete removes arbitrary key
        assertThat(admin.delete(stuck)).isTrue();
        assertThat(admin.inspect(stuck)).isEmpty();

        // Advance past TTL and purgeExpired removes expired COMPLETED record
        ext.advanceClock(Duration.ofMinutes(6));
        assertThat(admin.purgeExpired()).isEqualTo(1);
        assertThat(admin.inspect(done)).isEmpty();
    }

    @Test
    void leaseHeartbeatExtendsLeaseWhileRunning() throws Exception {
        Kvittering kv = ext.kvittering();
        IdempotencyKey key = IdempotencyKey.of("scope", "k-hb");
        RequestFingerprint fp = RequestFingerprint.ofPayload("slow");

        ClaimResult.Claimed claimed = (ClaimResult.Claimed) kv.claim(key, fp, Duration.ofMillis(300), Duration.ofHours(1));
        Instant initialLease = claimed.leaseUntil();

        try (AutoCloseable hb = kv.startLeaseHeartbeat(key, claimed.fenceToken(), Duration.ofMillis(300))) {
            // Advance logical clock so heartbeat writes a later lease_until
            ext.advanceClock(Duration.ofSeconds(5));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            Instant updatedLease = initialLease;
            while (System.nanoTime() < deadline && !updatedLease.isAfter(initialLease)) {
                List<IdempotencyRecord> rows = kv.admin().listInProgress(5);
                if (!rows.isEmpty() && rows.get(0).leaseUntil() != null) {
                    updatedLease = rows.get(0).leaseUntil();
                }
                Thread.sleep(25);
            }
            assertThat(updatedLease).isAfter(initialLease);
        }
    }
}
