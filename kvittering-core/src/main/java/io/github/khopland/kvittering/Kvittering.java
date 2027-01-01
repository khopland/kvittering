package io.github.khopland.kvittering;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main entry point for Kvittering's Postgres-backed idempotency engine.
 *
 * <p>Call {@link #start()} before serving traffic (or let {@code kvittering-spring-boot-starter} manage the
 * lifecycle) and {@link #close()} on shutdown.
 */
public final class Kvittering implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Kvittering.class);

    public static final Duration DEFAULT_TTL = Duration.ofHours(24);
    public static final Duration DEFAULT_LEASE_DURATION = Duration.ofSeconds(30);
    public static final Duration DEFAULT_WAIT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_SWEEP_INTERVAL = Duration.ofMinutes(5);
    public static final int DEFAULT_MAX_RESPONSE_BODY_BYTES = 1_048_576;

    static final int SWEEP_BATCH_SIZE = 500;
    private static final long WAIT_POLL_SLICE_MILLIS = 100L;
    private static final Duration MAX_HEARTBEAT_LIFETIME = Duration.ofMinutes(10);

    /** Functional action executed inside a plain-Java transaction managed by {@link #execute}. */
    @FunctionalInterface
    public interface TransactionalAction {
        StoredResponse run(Connection connection) throws Exception;
    }

    /** Result of {@link #execute}. */
    public record ExecutionOutcome(StoredResponse response, boolean replayed) {
        public ExecutionOutcome {
            Objects.requireNonNull(response, "response");
        }
    }

    private final DataSource dataSource;
    private final String schema;
    private final Clock clock;
    private final Duration defaultTtl;
    private final Duration leaseDuration;
    private final Duration defaultWaitTimeout;
    private final Duration sweepInterval;
    private final int maxResponseBodyBytes;
    private final boolean autoMigrate;
    private final KvitteringObserver observer;

    private final PostgresIdempotencyStore store;
    private final KvitteringAdmin admin;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile @Nullable ScheduledExecutorService sweeper;
    private volatile @Nullable ScheduledFuture<?> sweepTask;

    private Kvittering(Builder builder) {
        this.dataSource = builder.dataSource;
        this.schema = builder.schema;
        this.clock = builder.clock;
        this.defaultTtl = builder.defaultTtl;
        this.leaseDuration = builder.leaseDuration;
        this.defaultWaitTimeout = builder.defaultWaitTimeout;
        this.sweepInterval = builder.sweepInterval;
        this.maxResponseBodyBytes = builder.maxResponseBodyBytes;
        this.autoMigrate = builder.autoMigrate;
        this.observer = builder.observer;

        this.store = new PostgresIdempotencyStore(
                dataSource,
                schema,
                clock,
                builder.maxResponseBodyBytes);
        this.admin = new KvitteringAdmin(store, this::notifySwept, SWEEP_BATCH_SIZE);
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    /**
     * Migrates (when {@code autoMigrate} is enabled), verifies schema compatibility, and starts the
     * background expiry sweeper. Idempotent once started; safe to retry if startup failed.
     */
    public void start() {
        if (closed.get()) {
            throw new IllegalStateException("Kvittering has already been closed");
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        try {
            if (autoMigrate) {
                KvitteringSchema.migrate(dataSource, schema);
            }
            KvitteringSchema.verify(dataSource, schema);
            if (!sweepInterval.isZero()) {
                ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r ->
                        Thread.ofPlatform().daemon(true).name("kvittering-sweeper").unstarted(r));
                this.sweeper = exec;
                long intervalMillis = sweepInterval.toMillis();
                this.sweepTask = exec.scheduleWithFixedDelay(
                        this::runSweepSafely, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
            }
        } catch (RuntimeException | Error t) {
            started.set(false);
            throw t;
        }
    }

    public ClaimResult claim(IdempotencyKey key, RequestFingerprint fingerprint) {
        return claim(key, fingerprint, leaseDuration, defaultTtl);
    }

    public ClaimResult claim(
            IdempotencyKey key,
            RequestFingerprint fingerprint,
            Duration lease,
            Duration ttl) {
        ClaimResult result = store.claim(key, fingerprint, lease, ttl);
        recordClaimObservation(key, result);
        return result;
    }

    /**
     * Claims {@code key}, and if another caller holds an active lease and {@code onConcurrent == WAIT},
     * polls Postgres in short slices (without holding any DB connection) until completed, released,
     * lease expires, or {@code waitTimeout} elapses. Always performs a final check before returning.
     */
    public ClaimResult claimOrWait(
            IdempotencyKey key,
            RequestFingerprint fingerprint,
            Duration lease,
            Duration ttl,
            OnConcurrent onConcurrent,
            Duration waitTimeout) {
        Objects.requireNonNull(onConcurrent, "onConcurrent");
        Objects.requireNonNull(waitTimeout, "waitTimeout");

        ClaimResult first = store.claim(key, fingerprint, lease, ttl);
        if (onConcurrent == OnConcurrent.CONFLICT || !(first instanceof ClaimResult.InProgress)) {
            recordClaimObservation(key, first);
            return first;
        }
        if (waitTimeout.isZero() || waitTimeout.isNegative()) {
            recordClaimObservation(key, first);
            return first;
        }

        long startNanos = System.nanoTime();
        long deadlineNanos = startNanos + waitTimeout.toNanos();
        ClaimResult latest = first;
        while (latest instanceof ClaimResult.InProgress) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) {
                break;
            }
            long sleepMillis = Math.min(WAIT_POLL_SLICE_MILLIS, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNanos)));
            try {
                Thread.sleep(sleepMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
            latest = store.claim(key, fingerprint, lease, ttl);
        }
        if (latest instanceof ClaimResult.InProgress) {
            latest = store.claim(key, fingerprint, lease, ttl);
        }
        Duration waited = Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos));
        ClaimResult finalResult = latest;
        notifyObserver(() -> observer.onWaitCompleted(key, waited, finalResult));
        recordClaimObservation(key, finalResult);
        return finalResult;
    }

    /**
     * Completes a claimed record on the caller's JDBC connection (for atomic commit with domain writes).
     * Call {@link #recordCompleted(IdempotencyKey, int, int)} only after the transaction commits.
     */
    public void complete(
            Connection connection,
            IdempotencyKey key,
            UUID fenceToken,
            StoredResponse response,
            Duration ttl) {
        try {
            store.complete(connection, key, fenceToken, response, ttl);
        } catch (IdempotencyFenceLostException e) {
            notifyObserver(() -> observer.onFenceLost(key));
            throw e;
        }
    }

    /** Completes a claimed record in its own short transaction. */
    public void complete(
            IdempotencyKey key,
            UUID fenceToken,
            StoredResponse response,
            Duration ttl) {
        try {
            store.complete(key, fenceToken, response, ttl);
        } catch (IdempotencyFenceLostException e) {
            notifyObserver(() -> observer.onFenceLost(key));
            throw e;
        }
        recordCompleted(key, response.status(), response.bodyLength());
    }

    /** Notifies the configured observer that a transactional completion committed. */
    public void recordCompleted(IdempotencyKey key, int httpStatus, int bodyBytes) {
        notifyObserver(() -> observer.onCompleted(key, httpStatus, bodyBytes));
    }

    /** Releases an {@code IN_PROGRESS} claim (fenced by {@code fenceToken}). */
    public boolean release(IdempotencyKey key, UUID fenceToken) {
        boolean released = store.release(key, fenceToken);
        if (released) {
            notifyObserver(() -> observer.onReleased(key));
        }
        return released;
    }

    public boolean extendLease(IdempotencyKey key, UUID fenceToken, Duration lease) {
        return store.extendLease(key, fenceToken, lease);
    }

    /**
     * Starts a dedicated virtual-thread lease heartbeat for long-running {@code NON_TRANSACTIONAL} handlers.
     * Automatically terminates when closed, when the fence is lost, or after the maximum heartbeat lifetime.
     */
    public AutoCloseable startLeaseHeartbeat(IdempotencyKey key, UUID fenceToken, Duration lease) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fenceToken, "fenceToken");
        Objects.requireNonNull(lease, "lease");
        if (closed.get()) {
            return () -> {};
        }
        long periodMillis = Math.max(100L, lease.toMillis() / 3L);
        long maxDeadlineNanos = System.nanoTime() + MAX_HEARTBEAT_LIFETIME.toNanos();
        AtomicBoolean stopped = new AtomicBoolean();
        Thread thread = Thread.ofVirtual()
                .name("kvittering-heartbeat-" + key.key())
                .start(() -> {
                    while (!stopped.get() && !closed.get() && System.nanoTime() < maxDeadlineNanos) {
                        try {
                            Thread.sleep(periodMillis);
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (stopped.get() || closed.get()) {
                            return;
                        }
                        try {
                            if (!store.extendLease(key, fenceToken, lease)) {
                                return;
                            }
                        } catch (RuntimeException e) {
                            LOG.warn("Lease heartbeat failed for {}: {}", key, e.getMessage());
                        }
                    }
                });
        return () -> {
            if (stopped.compareAndSet(false, true)) {
                thread.interrupt();
            }
        };
    }

    /**
     * Convenience helper for plain-Java callers: runs {@code action} inside a JDBC transaction and
     * commits the returned {@link StoredResponse} atomically with any SQL executed on {@code connection}.
     */
    public ExecutionOutcome execute(
            IdempotencyKey key,
            RequestFingerprint fingerprint,
            OnConcurrent onConcurrent,
            Duration ttl,
            TransactionalAction action) {
        Objects.requireNonNull(action, "action");
        ClaimResult claim = claimOrWait(key, fingerprint, leaseDuration, ttl, onConcurrent, defaultWaitTimeout);
        if (claim instanceof ClaimResult.Completed completed) {
            return new ExecutionOutcome(completed.response(), true);
        }
        if (claim instanceof ClaimResult.FingerprintMismatch) {
            throw new FingerprintMismatchException(key);
        }
        if (claim instanceof ClaimResult.InProgress inProgress) {
            throw new IdempotencyConflictException(key, inProgress.leaseUntil());
        }
        ClaimResult.Claimed claimed = (ClaimResult.Claimed) claim;

        boolean committed = false;
        @Nullable StoredResponse response = null;
        try {
            try (Connection conn = dataSource.getConnection()) {
                boolean originalAutoCommit = conn.getAutoCommit();
                try {
                    conn.setAutoCommit(false);
                    response = Objects.requireNonNull(action.run(conn), "action returned null StoredResponse");
                    complete(conn, key, claimed.fenceToken(), response, ttl);
                    conn.commit();
                    committed = true;
                } catch (Exception e) {
                    if (e instanceof RuntimeException runtime) {
                        throw runtime;
                    }
                    throw new KvitteringException("Idempotent action failed for " + key, e);
                } finally {
                    if (!committed) {
                        try {
                            conn.rollback();
                        } catch (SQLException ignored) {
                            // Best-effort rollback before restoring autocommit
                        }
                    }
                    try {
                        conn.setAutoCommit(originalAutoCommit);
                    } catch (SQLException ignored) {
                        // Connection is returning to pool
                    }
                }
            } catch (SQLException e) {
                throw new KvitteringException("Database error during idempotent execution for " + key, e);
            }
        } finally {
            if (!committed) {
                try {
                    release(key, claimed.fenceToken());
                } catch (RuntimeException releaseFailure) {
                    LOG.warn("Failed to release idempotency claim {} after rollback: {}", key, releaseFailure.getMessage());
                }
            }
        }
        recordCompleted(key, response.status(), response.bodyLength());
        return new ExecutionOutcome(response, false);
    }

    public KvitteringAdmin admin() {
        return admin;
    }

    public KvitteringHealth health() {
        try {
            long inProgress = store.countInProgress();
            long expiredInProgress = store.countExpiredInProgress();
            return new KvitteringHealth(KvitteringHealth.Status.UP, inProgress, expiredInProgress);
        } catch (RuntimeException e) {
            return new KvitteringHealth(KvitteringHealth.Status.DOWN, -1, -1);
        }
    }

    public Clock clock() {
        return clock;
    }

    public Duration defaultTtl() {
        return defaultTtl;
    }

    public Duration leaseDuration() {
        return leaseDuration;
    }

    public Duration defaultWaitTimeout() {
        return defaultWaitTimeout;
    }

    public int maxResponseBodyBytes() {
        return maxResponseBodyBytes;
    }

    public String schema() {
        return schema;
    }

    private void runSweepSafely() {
        try {
            int total = 0;
            int deleted;
            do {
                deleted = store.sweepExpired(SWEEP_BATCH_SIZE);
                total += deleted;
            } while (deleted == SWEEP_BATCH_SIZE && !closed.get());
            if (total > 0) {
                notifySwept(total);
                LOG.debug("Swept {} expired idempotency records", total);
            }
        } catch (RuntimeException e) {
            LOG.warn("Failed to sweep expired idempotency records: {}", e.getMessage());
        }
    }

    private void notifySwept(int deleted) {
        notifyObserver(() -> observer.onSwept(deleted));
    }

    private void recordClaimObservation(IdempotencyKey key, ClaimResult result) {
        if (result instanceof ClaimResult.Claimed claimed) {
            notifyObserver(() -> observer.onClaimed(key, claimed.attempt()));
        } else if (result instanceof ClaimResult.Completed) {
            notifyObserver(() -> observer.onReplayed(key));
        } else if (result instanceof ClaimResult.InProgress) {
            notifyObserver(() -> observer.onConflict(key));
        } else if (result instanceof ClaimResult.FingerprintMismatch) {
            notifyObserver(() -> observer.onFingerprintMismatch(key));
        }
    }

    private void notifyObserver(Runnable callback) {
        try {
            callback.run();
        } catch (RuntimeException e) {
            LOG.warn("KvitteringObserver threw an exception: {}", e.getMessage());
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            ScheduledFuture<?> task = this.sweepTask;
            if (task != null) {
                task.cancel(false);
            }
            ScheduledExecutorService exec = this.sweeper;
            if (exec != null) {
                exec.shutdownNow();
            }
        }
    }

    public static final class Builder {
        private final DataSource dataSource;
        private String schema = KvitteringSchema.DEFAULT_NAME;
        private Clock clock = Clock.systemUTC();
        private Duration defaultTtl = DEFAULT_TTL;
        private Duration leaseDuration = DEFAULT_LEASE_DURATION;
        private Duration defaultWaitTimeout = DEFAULT_WAIT_TIMEOUT;
        private Duration sweepInterval = DEFAULT_SWEEP_INTERVAL;
        private int maxResponseBodyBytes = DEFAULT_MAX_RESPONSE_BODY_BYTES;
        private boolean autoMigrate = true;
        private KvitteringObserver observer = KvitteringObserver.NOOP;

        private Builder(DataSource dataSource) {
            this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        }

        public Builder schema(String schema) {
            this.schema = KvitteringSchema.requireValidSchema(schema);
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public Builder defaultTtl(Duration defaultTtl) {
            requirePositive(defaultTtl, "defaultTtl");
            this.defaultTtl = defaultTtl;
            return this;
        }

        public Builder leaseDuration(Duration leaseDuration) {
            requirePositive(leaseDuration, "leaseDuration");
            this.leaseDuration = leaseDuration;
            return this;
        }

        public Builder defaultWaitTimeout(Duration defaultWaitTimeout) {
            Objects.requireNonNull(defaultWaitTimeout, "defaultWaitTimeout");
            if (defaultWaitTimeout.isNegative()) {
                throw new IllegalArgumentException("defaultWaitTimeout must not be negative");
            }
            this.defaultWaitTimeout = defaultWaitTimeout;
            return this;
        }

        /** Set to {@link Duration#ZERO} to disable background sweeping. */
        public Builder sweepInterval(Duration sweepInterval) {
            Objects.requireNonNull(sweepInterval, "sweepInterval");
            if (sweepInterval.isNegative()) {
                throw new IllegalArgumentException("sweepInterval must not be negative");
            }
            this.sweepInterval = sweepInterval;
            return this;
        }

        public Builder maxResponseBodyBytes(int bytes) {
            if (bytes <= 0) {
                throw new IllegalArgumentException("maxResponseBodyBytes must be positive");
            }
            this.maxResponseBodyBytes = bytes;
            return this;
        }

        public Builder autoMigrate(boolean autoMigrate) {
            this.autoMigrate = autoMigrate;
            return this;
        }

        public Builder observer(KvitteringObserver observer) {
            this.observer = Objects.requireNonNull(observer, "observer");
            return this;
        }

        public Kvittering build() {
            return new Kvittering(this);
        }

        private static void requirePositive(Duration d, String name) {
            Objects.requireNonNull(d, name);
            if (d.isZero() || d.isNegative()) {
                throw new IllegalArgumentException(name + " must be positive: " + d);
            }
        }
    }
}
