package io.github.khopland.kvittering.test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.khopland.kvittering.ClaimResult;
import io.github.khopland.kvittering.FingerprintMismatchException;
import io.github.khopland.kvittering.IdempotencyConflictException;
import io.github.khopland.kvittering.IdempotencyFenceLostException;
import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.InvalidIdempotencyKeyException;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.KvitteringHealth;
import io.github.khopland.kvittering.KvitteringSchema;
import io.github.khopland.kvittering.OnConcurrent;
import io.github.khopland.kvittering.RequestFingerprint;
import io.github.khopland.kvittering.ResponseTooLargeException;
import io.github.khopland.kvittering.StoredHeader;
import io.github.khopland.kvittering.StoredResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class KvitteringCoreTest {

    @RegisterExtension
    final KvitteringExtension ext = new KvitteringExtension();

    @Test
    void parsesRawAndStructuredFieldIdempotencyKeyHeaders() {
        assertThat(IdempotencyKey.parseHeader("abc-123")).isEqualTo("abc-123");
        assertThat(IdempotencyKey.parseHeader("  \"abc-123\"  ")).isEqualTo("abc-123");
        assertThat(IdempotencyKey.parseHeader("\"a\\\"b\\\\c\"")).isEqualTo("a\"b\\c");

        assertThatThrownBy(() -> IdempotencyKey.parseHeader(null))
                .isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("   "))
                .isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("a".repeat(256)))
                .isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("bad\nkey"))
                .isInstanceOf(InvalidIdempotencyKeyException.class);
    }

    @Test
    void claimCompleteAndReplayPreservesHeadersAndLargeGzippedBody() {
        Kvittering kv = ext.kvittering();
        IdempotencyKey key = IdempotencyKey.of("user:1:POST:/api/orders", "k-1");
        RequestFingerprint fp = RequestFingerprint.ofPayload("{\"item\":\"book\"}");

        ClaimResult first = kv.claim(key, fp);
        assertThat(first).isInstanceOf(ClaimResult.Claimed.class);
        ClaimResult.Claimed claimed = (ClaimResult.Claimed) first;
        assertThat(claimed.attempt()).isEqualTo(1);

        // Body > 4KB triggers transparent GZIP storage and decompression
        String largePayload = "{\"data\":\"" + "x".repeat(12_000) + "\"}";
        List<StoredHeader> headers = List.of(
                new StoredHeader("Location", "/api/orders/42"),
                new StoredHeader("ETag", "\"v1\""),
                new StoredHeader("X-Special", "quote\"and\\slash\nline"));
        StoredResponse response = new StoredResponse(
                201, "application/json", headers, largePayload.getBytes(StandardCharsets.UTF_8));

        kv.complete(key, claimed.fenceToken(), response, Duration.ofHours(24));

        ClaimResult second = kv.claim(key, fp);
        assertThat(second).isInstanceOf(ClaimResult.Completed.class);
        ClaimResult.Completed completed = (ClaimResult.Completed) second;
        assertThat(completed.response()).isEqualTo(response);
        assertThat(new String(completed.response().body(), StandardCharsets.UTF_8)).isEqualTo(largePayload);
    }

    @Test
    void rejectsFingerprintMismatchOnCompletedAndInProgress() {
        Kvittering kv = ext.kvittering();
        IdempotencyKey key = IdempotencyKey.of("user:1:POST:/api/orders", "k-fp");
        RequestFingerprint fp1 = RequestFingerprint.ofPayload("{\"amount\":100}");
        RequestFingerprint fp2 = RequestFingerprint.ofPayload("{\"amount\":999}");

        ClaimResult.Claimed claimed = (ClaimResult.Claimed) kv.claim(key, fp1);
        assertThat(kv.claim(key, fp2)).isInstanceOf(ClaimResult.FingerprintMismatch.class);

        kv.complete(key, claimed.fenceToken(), StoredResponse.okJson("{\"ok\":true}"), Duration.ofHours(1));
        assertThat(kv.claim(key, fp2)).isInstanceOf(ClaimResult.FingerprintMismatch.class);
    }

    @Test
    void leaseExpiryAllowsTakeoverAndFencesOutStaleNode() {
        Kvittering kv = ext.kvittering();
        IdempotencyKey key = IdempotencyKey.of("user:1:POST:/api/orders", "k-lease");
        RequestFingerprint fp = RequestFingerprint.ofPayload("payload");

        ClaimResult.Claimed nodeA = (ClaimResult.Claimed) kv.claim(key, fp, Duration.ofSeconds(30), Duration.ofHours(1));
        assertThat(nodeA.attempt()).isEqualTo(1);

        // Before lease expires: concurrent caller sees InProgress
        assertThat(kv.claim(key, fp)).isInstanceOf(ClaimResult.InProgress.class);

        // Advance clock past lease expiry: Node B takes over
        ext.advanceClock(Duration.ofSeconds(31));
        ClaimResult takeover = kv.claim(key, fp, Duration.ofSeconds(30), Duration.ofHours(1));
        assertThat(takeover).isInstanceOf(ClaimResult.Claimed.class);
        ClaimResult.Claimed nodeB = (ClaimResult.Claimed) takeover;
        assertThat(nodeB.attempt()).isEqualTo(2);
        assertThat(nodeB.fenceToken()).isNotEqualTo(nodeA.fenceToken());

        // Zombie Node A cannot complete or release Node B's claim
        assertThatThrownBy(() -> kv.complete(key, nodeA.fenceToken(), StoredResponse.okJson("{}"), Duration.ofHours(1)))
                .isInstanceOf(IdempotencyFenceLostException.class);
        assertThat(kv.release(key, nodeA.fenceToken())).isFalse();

        // Node B completes cleanly
        kv.complete(key, nodeB.fenceToken(), StoredResponse.okJson("{\"winner\":\"B\"}"), Duration.ofHours(1));
        ClaimResult.Completed replay = (ClaimResult.Completed) kv.claim(key, fp);
        assertThat(new String(replay.response().body(), StandardCharsets.UTF_8)).isEqualTo("{\"winner\":\"B\"}");
    }

    @Test
    void ttlExpiryAllowsImmediateReclaimAndSweeperDeletesExpiredRows() {
        Kvittering kv = ext.kvittering();
        IdempotencyKey key1 = IdempotencyKey.of("scope", "k-ttl-1");
        IdempotencyKey key2 = IdempotencyKey.of("scope", "k-ttl-2");
        RequestFingerprint fp1 = RequestFingerprint.ofPayload("v1");
        RequestFingerprint fp2 = RequestFingerprint.ofPayload("v2");

        ClaimResult.Claimed c1 = (ClaimResult.Claimed) kv.claim(key1, fp1, Duration.ofSeconds(30), Duration.ofMinutes(10));
        kv.complete(key1, c1.fenceToken(), StoredResponse.okJson("{\"v\":1}"), Duration.ofMinutes(10));

        ClaimResult.Claimed c2 = (ClaimResult.Claimed) kv.claim(key2, fp1, Duration.ofSeconds(30), Duration.ofMinutes(10));
        kv.complete(key2, c2.fenceToken(), StoredResponse.okJson("{\"v\":1}"), Duration.ofMinutes(10));

        // Advance past TTL: key1 can be reclaimed even with a brand new fingerprint before sweeper runs
        ext.advanceClock(Duration.ofMinutes(11));
        ClaimResult reclaimed = kv.claim(key1, fp2, Duration.ofSeconds(30), Duration.ofMinutes(10));
        assertThat(reclaimed).isInstanceOf(ClaimResult.Claimed.class);

        // Sweeper removes expired completed key2, leaves active IN_PROGRESS key1
        assertThat(kv.sweepExpired(100)).isEqualTo(1);
        assertThat(kv.inspect(key2)).isEmpty();
        assertThat(kv.inspect(key1)).isPresent();
    }

    @Test
    void releaseAllowsImmediateRetryWithSameKey() {
        Kvittering kv = ext.kvittering();
        IdempotencyKey key = IdempotencyKey.of("scope", "k-release");
        RequestFingerprint fp = RequestFingerprint.ofPayload("req");

        ClaimResult.Claimed first = (ClaimResult.Claimed) kv.claim(key, fp);
        assertThat(kv.release(key, first.fenceToken())).isTrue();

        ClaimResult second = kv.claim(key, fp);
        assertThat(second).isInstanceOf(ClaimResult.Claimed.class);
    }

    @Test
    void transactionalExecuteRollsBackDomainWriteAndReleasesClaimOnFailure() throws Exception {
        try (Connection conn = ext.database().dataSource().getConnection();
                Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE orders (id TEXT PRIMARY KEY)");
        }

        Kvittering kv = ext.kvittering();
        IdempotencyKey key = IdempotencyKey.of("user:1:POST:/orders", "k-tx");
        RequestFingerprint fp = RequestFingerprint.ofPayload("order-1");

        // First attempt inserts order then throws -> both order and claim must roll back/release
        assertThatThrownBy(() -> kv.execute(key, fp, OnConcurrent.CONFLICT, Duration.ofHours(1), conn -> {
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO orders (id) VALUES (?)")) {
                ps.setString(1, "order-1");
                ps.executeUpdate();
            }
            throw new IllegalStateException("downstream boom");
        })).isInstanceOf(IllegalStateException.class);

        assertThat(countOrders()).isZero();
        assertThat(kv.inspect(key)).isEmpty();

        // Retry succeeds atomically
        Kvittering.ExecutionOutcome firstOk = kv.execute(key, fp, OnConcurrent.CONFLICT, Duration.ofHours(1), conn -> {
            try (PreparedStatement ps = conn.prepareStatement("INSERT INTO orders (id) VALUES (?)")) {
                ps.setString(1, "order-1");
                ps.executeUpdate();
            }
            return StoredResponse.okJson("{\"id\":\"order-1\"}");
        });
        assertThat(firstOk.replayed()).isFalse();
        assertThat(countOrders()).isEqualTo(1);

        // Duplicate replays without touching orders table again
        Kvittering.ExecutionOutcome replay = kv.execute(key, fp, OnConcurrent.CONFLICT, Duration.ofHours(1), conn -> {
            throw new AssertionError("Should not execute handler on replay");
        });
        assertThat(replay.replayed()).isTrue();
        assertThat(new String(replay.response().body(), StandardCharsets.UTF_8)).isEqualTo("{\"id\":\"order-1\"}");
    }

    @Test
    void concurrentVirtualThreadsStormExecutesExactlyOnceAndWaitersReplayAcrossNodes() throws Exception {
        // Two separate Kvittering instances with separate pools simulating two app nodes
        try (var poolB = ext.database().newPool(10);
                var nodeB = Kvittering.builder(poolB)
                        .clock(ext.clock())
                        .autoMigrate(false)
                        .sweepInterval(Duration.ZERO)
                        .build()) {
            nodeB.start();
            Kvittering nodeA = ext.kvittering();

            IdempotencyKey key = IdempotencyKey.of("user:7:POST:/pay", "k-storm");
            RequestFingerprint fp = RequestFingerprint.ofPayload("{\"cents\":5000}");
            AtomicInteger executions = new AtomicInteger();
            CountDownLatch handlerEntered = new CountDownLatch(1);
            CountDownLatch releaseHandler = new CountDownLatch(1);

            int totalCallers = 16;
            List<Future<Kvittering.ExecutionOutcome>> futures = new ArrayList<>();
            try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
                for (int i = 0; i < totalCallers; i++) {
                    Kvittering target = (i % 2 == 0) ? nodeA : nodeB;
                    Callable<Kvittering.ExecutionOutcome> task = () -> target.execute(
                            key,
                            fp,
                            OnConcurrent.WAIT,
                            Duration.ofHours(1),
                            conn -> {
                                executions.incrementAndGet();
                                handlerEntered.countDown();
                                assertThat(releaseHandler.await(5, TimeUnit.SECONDS)).isTrue();
                                return StoredResponse.okJson("{\"paid\":true}");
                            });
                    futures.add(exec.submit(task));
                }

                assertThat(handlerEntered.await(5, TimeUnit.SECONDS)).isTrue();
                releaseHandler.countDown();

                int replayedCount = 0;
                int freshCount = 0;
                for (Future<Kvittering.ExecutionOutcome> f : futures) {
                    Kvittering.ExecutionOutcome outcome = f.get(10, TimeUnit.SECONDS);
                    assertThat(new String(outcome.response().body(), StandardCharsets.UTF_8))
                            .isEqualTo("{\"paid\":true}");
                    if (outcome.replayed()) {
                        replayedCount++;
                    } else {
                        freshCount++;
                    }
                }
                assertThat(executions.get()).isEqualTo(1);
                assertThat(freshCount).isEqualTo(1);
                assertThat(replayedCount).isEqualTo(totalCallers - 1);
            }
        }
    }

    @Test
    void enforcesMaxResponseBodySizeAndConflictAndFingerprintExceptions() {
        try (Kvittering small = Kvittering.builder(ext.database().dataSource())
                .clock(ext.clock())
                .autoMigrate(false)
                .sweepInterval(Duration.ZERO)
                .maxResponseBodyBytes(16)
                .build()) {
            small.start();
            IdempotencyKey key = IdempotencyKey.of("scope", "k-big");
            RequestFingerprint fp = RequestFingerprint.ofPayload("x");
            ClaimResult.Claimed c = (ClaimResult.Claimed) small.claim(key, fp);

            assertThatThrownBy(() -> small.complete(
                            key, c.fenceToken(), StoredResponse.okJson("01234567890123456789"), Duration.ofMinutes(5)))
                    .isInstanceOf(ResponseTooLargeException.class);

            // Conflict in execute()
            assertThatThrownBy(() -> small.execute(key, fp, OnConcurrent.CONFLICT, Duration.ofMinutes(5), conn -> {
                throw new AssertionError("should conflict");
            })).isInstanceOf(IdempotencyConflictException.class);

            // Fingerprint mismatch in execute()
            assertThatThrownBy(() -> small.execute(
                            key, RequestFingerprint.ofPayload("y"), OnConcurrent.CONFLICT, Duration.ofMinutes(5), conn -> {
                                throw new AssertionError("should mismatch");
                            }))
                    .isInstanceOf(FingerprintMismatchException.class);
        }
    }

    @Test
    void idempotentSchemaMigrationAndHealthReport() {
        // Running migrate twice must be safe
        KvitteringSchema.migrate(ext.database().dataSource());
        KvitteringSchema.migrate(ext.database().dataSource());

        KvitteringHealth health = ext.kvittering().health();
        assertThat(health.status()).isIn(KvitteringHealth.Status.UP, KvitteringHealth.Status.DEGRADED);
        assertThat(health.inProgress()).isZero();
        assertThat(health.expiredInProgress()).isZero();
    }

    private int countOrders() throws Exception {
        try (Connection conn = ext.database().dataSource().getConnection();
                Statement st = conn.createStatement();
                ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM orders")) {
            rs.next();
            return rs.getInt(1);
        }
    }
}
