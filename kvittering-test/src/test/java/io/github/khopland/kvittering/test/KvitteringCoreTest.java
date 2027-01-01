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
import io.github.khopland.kvittering.KvitteringException;
import io.github.khopland.kvittering.KvitteringHealth;
import io.github.khopland.kvittering.KvitteringObserver;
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
    void parsesStrictRawAndStructuredFieldHeadersAndShortensLongScopes() {
        assertThat(IdempotencyKey.parseHeader("abc-123")).isEqualTo("abc-123");
        assertThat(IdempotencyKey.parseHeader("  \"abc-123\"  ")).isEqualTo("abc-123");
        assertThat(IdempotencyKey.parseHeader("\"a\\\"b\\\\c\"")).isEqualTo("a\"b\\c");
        assertThat(IdempotencyKey.parseHeader("\"space ok\"")).isEqualTo("space ok");

        // M7: malformed quoted strings, RFC 8941 params, unquoted spaces, non-ASCII, control chars
        assertThatThrownBy(() -> IdempotencyKey.parseHeader(null)).isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("   ")).isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("a".repeat(256))).isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("bad\nkey")).isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("\"abc\";a=1")).isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("\"unclosed")).isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("has space")).isInstanceOf(InvalidIdempotencyKeyException.class);
        assertThatThrownBy(() -> IdempotencyKey.parseHeader("norsk-æøå")).isInstanceOf(InvalidIdempotencyKeyException.class);

        // M6: long scopes are hashed deterministically instead of throwing
        String longScopeA = "user:" + "a".repeat(600) + ":1";
        String longScopeB = "user:" + "a".repeat(600) + ":2";
        IdempotencyKey kA = IdempotencyKey.of(longScopeA, "k1");
        IdempotencyKey kB = IdempotencyKey.of(longScopeB, "k1");
        assertThat(kA.scope().length()).isLessThanOrEqualTo(IdempotencyKey.MAX_SCOPE_LENGTH);
        assertThat(kA.scope()).isNotEqualTo(kB.scope());
        assertThat(IdempotencyKey.of(longScopeA, "k1").scope()).isEqualTo(kA.scope());
    }

    @Test
    void claimCompleteAndReplayPreservesHeadersAndLargeBody() {
        Kvittering kv = ext.kvittering();
        IdempotencyKey key = IdempotencyKey.of("user:1:POST:/api/orders", "k-1");
        RequestFingerprint fp = RequestFingerprint.ofPayload("{\"item\":\"book\"}");

        ClaimResult first = kv.claim(key, fp);
        assertThat(first).isInstanceOf(ClaimResult.Claimed.class);
        ClaimResult.Claimed claimed = (ClaimResult.Claimed) first;
        assertThat(claimed.attempt()).isEqualTo(1);

        String largePayload = "{\"data\":\"" + "x".repeat(12_000) + "\"}";
        List<StoredHeader> headers = List.of(
                new StoredHeader("Location", "/api/orders/42"),
                new StoredHeader("ETag", "\"v1\""),
                new StoredHeader("X-With-Colon", "a:b:c"));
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
        assertThat(kv.claim(key, fp)).isInstanceOf(ClaimResult.InProgress.class);

        ext.advanceClock(Duration.ofSeconds(31));
        ClaimResult takeover = kv.claim(key, fp, Duration.ofSeconds(30), Duration.ofHours(1));
        assertThat(takeover).isInstanceOf(ClaimResult.Claimed.class);
        ClaimResult.Claimed nodeB = (ClaimResult.Claimed) takeover;
        assertThat(nodeB.attempt()).isEqualTo(2);
        assertThat(nodeB.fenceToken()).isNotEqualTo(nodeA.fenceToken());

        assertThatThrownBy(() -> kv.complete(key, nodeA.fenceToken(), StoredResponse.okJson("{}"), Duration.ofHours(1)))
                .isInstanceOf(IdempotencyFenceLostException.class);
        assertThat(kv.release(key, nodeA.fenceToken())).isFalse();

        kv.complete(key, nodeB.fenceToken(), StoredResponse.okJson("{\"winner\":\"B\"}"), Duration.ofHours(1));
        ClaimResult.Completed replay = (ClaimResult.Completed) kv.claim(key, fp);
        assertThat(new String(replay.response().body(), StandardCharsets.UTF_8)).isEqualTo("{\"winner\":\"B\"}");
    }

    @Test
    void ttlExpiryReclaimsCompletedAndOrphanedInProgressAndSweeperHandlesBoth() {
        Kvittering kv = ext.kvittering();
        IdempotencyKey key1 = IdempotencyKey.of("scope", "k-ttl-1");
        IdempotencyKey key2 = IdempotencyKey.of("scope", "k-ttl-2");
        IdempotencyKey orphan = IdempotencyKey.of("scope", "k-orphan");
        IdempotencyKey orphanReclaim = IdempotencyKey.of("scope", "k-orphan-reclaim");
        RequestFingerprint fp1 = RequestFingerprint.ofPayload("v1");
        RequestFingerprint fp2 = RequestFingerprint.ofPayload("v2");

        ClaimResult.Claimed c1 = (ClaimResult.Claimed) kv.claim(key1, fp1, Duration.ofSeconds(30), Duration.ofMinutes(10));
        kv.complete(key1, c1.fenceToken(), StoredResponse.okJson("{\"v\":1}"), Duration.ofMinutes(10));

        ClaimResult.Claimed c2 = (ClaimResult.Claimed) kv.claim(key2, fp1, Duration.ofSeconds(30), Duration.ofMinutes(10));
        kv.complete(key2, c2.fenceToken(), StoredResponse.okJson("{\"v\":1}"), Duration.ofMinutes(10));

        // M1: orphaned IN_PROGRESS rows left behind by crashed nodes
        kv.claim(orphan, fp1, Duration.ofSeconds(30), Duration.ofMinutes(10));
        kv.claim(orphanReclaim, fp1, Duration.ofSeconds(30), Duration.ofMinutes(10));

        ext.advanceClock(Duration.ofMinutes(11));

        // Both expired COMPLETED and orphaned IN_PROGRESS can be reclaimed with a brand-new fingerprint
        assertThat(kv.claim(key1, fp2, Duration.ofSeconds(30), Duration.ofMinutes(10)))
                .isInstanceOf(ClaimResult.Claimed.class);
        assertThat(kv.claim(orphanReclaim, fp2, Duration.ofSeconds(30), Duration.ofMinutes(10)))
                .isInstanceOf(ClaimResult.Claimed.class);

        // Sweeper removes expired COMPLETED (key2) AND orphaned expired IN_PROGRESS (orphan), keeping active claims
        assertThat(kv.admin().purgeExpired()).isEqualTo(2);
        assertThat(kv.admin().inspect(key2)).isEmpty();
        assertThat(kv.admin().inspect(orphan)).isEmpty();
        assertThat(kv.admin().inspect(key1)).isPresent();
        assertThat(kv.admin().inspect(orphanReclaim)).isPresent();
    }

    @Test
    void sweeperNeverDeletesConcurrentlyReclaimedClaim() throws Exception {
        // C2 regression: hold a row lock while reclaiming an expired record and run sweeper concurrently
        Kvittering kv = ext.kvittering();
        IdempotencyKey key = IdempotencyKey.of("scope", "k-race-sweep");
        RequestFingerprint fp = RequestFingerprint.ofPayload("v1");

        ClaimResult.Claimed c = (ClaimResult.Claimed) kv.claim(key, fp, Duration.ofSeconds(10), Duration.ofMinutes(5));
        kv.complete(key, c.fenceToken(), StoredResponse.okJson("{}"), Duration.ofMinutes(5));
        ext.advanceClock(Duration.ofMinutes(6));

        try (Connection locker = ext.database().dataSource().getConnection()) {
            locker.setAutoCommit(false);
            try (PreparedStatement ps = locker.prepareStatement(
                    "SELECT status FROM kvittering.record WHERE scope = ? AND idempotency_key = ? FOR UPDATE")) {
                ps.setString(1, key.scope());
                ps.setString(2, key.key());
                ps.executeQuery().next();
            }

            // Sweeper uses FOR UPDATE SKIP LOCKED -> skips the locked row (deletes 0)
            assertThat(kv.admin().purgeExpired()).isZero();
            locker.rollback();
        }

        // Now reclaim it -> sweeper must NOT delete the newly claimed IN_PROGRESS row
        ClaimResult.Claimed reclaimed = (ClaimResult.Claimed) kv.claim(key, fp, Duration.ofSeconds(30), Duration.ofMinutes(5));
        assertThat(kv.admin().purgeExpired()).isZero();
        assertThat(kv.admin().inspect(key)).isPresent();
        assertThat(kv.admin().inspect(key).get().fenceToken()).isEqualTo(reclaimed.fenceToken());
    }

    @Test
    void executeRollsBackDomainWriteOnExceptionAndOnErrorAndDoesNotStallSmallPool() throws Exception {
        try (Connection conn = ext.database().dataSource().getConnection();
                Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE orders (id TEXT PRIMARY KEY)");
        }

        // H7: small pool of size 2 must never stall during execute()
        AtomicInteger completedCount = new AtomicInteger();
        try (var smallPool = ext.database().newPool(2);
                Kvittering kv = Kvittering.builder(smallPool)
                        .clock(ext.clock())
                        .autoMigrate(false)
                        .sweepInterval(Duration.ZERO)
                        .observer(new KvitteringObserver() {
                            @Override
                            public void onCompleted(IdempotencyKey key, int httpStatus, int bodyBytes) {
                                completedCount.incrementAndGet();
                            }
                        })
                        .build()) {
            kv.start();

            IdempotencyKey key = IdempotencyKey.of("user:1:POST:/orders", "k-tx");
            RequestFingerprint fp = RequestFingerprint.ofPayload("order-1");

            // C1 regression: throwing an Error (not just Exception) MUST roll back domain write and release claim!
            assertThatThrownBy(() -> kv.execute(key, fp, OnConcurrent.CONFLICT, Duration.ofHours(1), conn -> {
                try (PreparedStatement ps = conn.prepareStatement("INSERT INTO orders (id) VALUES (?)")) {
                    ps.setString(1, "order-err");
                    ps.executeUpdate();
                }
                throw new AssertionError("fatal error");
            })).isInstanceOf(AssertionError.class);

            assertThat(countOrders()).isZero();
            assertThat(kv.admin().inspect(key)).isEmpty();
            assertThat(completedCount.get()).isZero();

            // Exception also rolls back
            assertThatThrownBy(() -> kv.execute(key, fp, OnConcurrent.CONFLICT, Duration.ofHours(1), conn -> {
                try (PreparedStatement ps = conn.prepareStatement("INSERT INTO orders (id) VALUES (?)")) {
                    ps.setString(1, "order-ex");
                    ps.executeUpdate();
                }
                throw new IllegalStateException("downstream boom");
            })).isInstanceOf(IllegalStateException.class);

            assertThat(countOrders()).isZero();
            assertThat(kv.admin().inspect(key)).isEmpty();
            assertThat(completedCount.get()).isZero();

            // Retry succeeds atomically and fires onCompleted after commit (M4)
            Kvittering.ExecutionOutcome firstOk = kv.execute(key, fp, OnConcurrent.CONFLICT, Duration.ofHours(1), conn -> {
                try (PreparedStatement ps = conn.prepareStatement("INSERT INTO orders (id) VALUES (?)")) {
                    ps.setString(1, "order-1");
                    ps.executeUpdate();
                }
                return StoredResponse.okJson("{\"id\":\"order-1\"}");
            });
            assertThat(firstOk.replayed()).isFalse();
            assertThat(countOrders()).isEqualTo(1);
            assertThat(completedCount.get()).isEqualTo(1);

            Kvittering.ExecutionOutcome replay = kv.execute(key, fp, OnConcurrent.CONFLICT, Duration.ofHours(1), conn -> {
                throw new AssertionError("Should not execute handler on replay");
            });
            assertThat(replay.replayed()).isTrue();
            assertThat(new String(replay.response().body(), StandardCharsets.UTF_8)).isEqualTo("{\"id\":\"order-1\"}");
        }
    }

    @Test
    void concurrentVirtualThreadsStormAndWaitLeaseExpiryWorkAcrossNodes() throws Exception {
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

            // H5: WAIT notices lease expiring mid-wait and takes over
            IdempotencyKey expiryKey = IdempotencyKey.of("scope", "k-wait-expiry");
            nodeA.claim(expiryKey, fp, Duration.ofSeconds(10), Duration.ofHours(1));
            try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
                Future<ClaimResult> waiter = exec.submit(() -> nodeB.claimOrWait(
                        expiryKey, fp, Duration.ofSeconds(30), Duration.ofHours(1), OnConcurrent.WAIT, Duration.ofSeconds(2)));
                Thread.sleep(50);
                ext.advanceClock(Duration.ofSeconds(15));
                assertThat(waiter.get(3, TimeUnit.SECONDS)).isInstanceOf(ClaimResult.Claimed.class);
            }
        }
    }

    @Test
    void throwingObserverDoesNotBreakClaimsAndStartRetriesAfterFailure() throws Exception {
        // M4: throwing observer never leaks or aborts
        try (Kvittering kv = Kvittering.builder(ext.database().dataSource())
                .clock(ext.clock())
                .autoMigrate(false)
                .sweepInterval(Duration.ZERO)
                .observer(new KvitteringObserver() {
                    @Override
                    public void onClaimed(IdempotencyKey key, int attempt) {
                        throw new RuntimeException("observer boom");
                    }
                })
                .build()) {
            kv.start();
            IdempotencyKey key = IdempotencyKey.of("scope", "k-obs");
            ClaimResult claimed = kv.claim(key, RequestFingerprint.ofPayload("x"));
            assertThat(claimed).isInstanceOf(ClaimResult.Claimed.class);
        }

        // M2: uppercase schema rejected
        assertThatThrownBy(() -> KvitteringSchema.requireValidSchema("MySchema"))
                .isInstanceOf(IllegalArgumentException.class);

        // M10 + M11: start() fails on empty DB with autoMigrate=false, and succeeds on retry after migrating
        try (TestDatabase emptyDb = TestDatabase.empty();
                Kvittering kv = Kvittering.builder(emptyDb.dataSource())
                        .autoMigrate(false)
                        .sweepInterval(Duration.ZERO)
                        .build()) {
            assertThatThrownBy(kv::start).isInstanceOf(KvitteringException.class);
            KvitteringSchema.migrate(emptyDb.dataSource());
            kv.start(); // M11: retry works!
            assertThat(kv.health().status()).isEqualTo(KvitteringHealth.Status.UP);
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

            assertThatThrownBy(() -> small.execute(key, fp, OnConcurrent.CONFLICT, Duration.ofMinutes(5), conn -> {
                throw new AssertionError("should conflict");
            })).isInstanceOf(IdempotencyConflictException.class);

            assertThatThrownBy(() -> small.execute(
                            key, RequestFingerprint.ofPayload("y"), OnConcurrent.CONFLICT, Duration.ofMinutes(5), conn -> {
                                throw new AssertionError("should mismatch");
                            }))
                    .isInstanceOf(FingerprintMismatchException.class);
        }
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
