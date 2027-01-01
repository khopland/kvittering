package io.github.khopland.kvittering;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
    public static final int DEFAULT_SWEEP_BATCH_SIZE = 500;
    public static final int DEFAULT_COMPRESSION_THRESHOLD_BYTES = 4_096;
    public static final int DEFAULT_MAX_RESPONSE_BODY_BYTES = 1_048_576;
    public static final String DEFAULT_NOTIFY_CHANNEL = "kvittering_events";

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
    private final int sweepBatchSize;
    private final int maxResponseBodyBytes;
    private final boolean autoMigrate;
    private final boolean verifySchema;
    private final KvitteringObserver observer;

    private final PostgresIdempotencyStore store;
    private final CompletionNotifier notifier;
    private final KvitteringAdmin admin;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile @Nullable ScheduledExecutorService maintenanceExecutor;
    private volatile @Nullable ScheduledFuture<?> sweepTask;

    private Kvittering(Builder builder) {
        this.dataSource = builder.dataSource;
        this.schema = builder.schema;
        this.clock = builder.clock;
        this.defaultTtl = builder.defaultTtl;
        this.leaseDuration = builder.leaseDuration;
        this.defaultWaitTimeout = builder.defaultWaitTimeout;
        this.sweepInterval = builder.sweepInterval;
        this.sweepBatchSize = builder.sweepBatchSize;
        this.maxResponseBodyBytes = builder.maxResponseBodyBytes;
        this.autoMigrate = builder.autoMigrate;
        this.verifySchema = builder.verifySchema;
        this.observer = builder.observer;

        this.store = new PostgresIdempotencyStore(
                dataSource,
                schema,
                clock,
                builder.compressionThresholdBytes,
                builder.maxResponseBodyBytes);
        DataSource listenDs =
                builder.notificationDataSource != null ? builder.notificationDataSource : dataSource;
        this.notifier = new CompletionNotifier(
                dataSource, listenDs, builder.notifyChannel, builder.enableListenNotify);
        this.admin = new KvitteringAdmin(store, notifier, observer, sweepBatchSize);
    }

    public static Builder builder(DataSource dataSource) {
        return new Builder(dataSource);
    }

    /**
     * Runs schema migration (if {@code autoMigrate} is enabled), starts the {@code LISTEN} thread and
     * background expiry sweeper. Idempotent if called more than once.
     */
    public void start() {
        if (closed.get()) {
            throw new IllegalStateException("Kvittering has already been closed");
        }
        if (!started.compareAndSet(false, true)) {
            return;
        }
        if (autoMigrate) {
            KvitteringSchema.migrate(dataSource, schema);
        } else if (verifySchema) {
            KvitteringSchema.verify(dataSource, schema);
        }
        notifier.start();
        ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r ->
                Thread.ofPlatform().daemon(true).name("kvittering-maintenance").unstarted(r));
        this.maintenanceExecutor = exec;
        if (!sweepInterval.isZero()) {
            long intervalMillis = sweepInterval.toMillis();
            this.sweepTask = exec.scheduleWithFixedDelay(
                    this::runSweepSafely, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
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
     * parks the calling thread (without holding any DB connection) until notified of completion/release
     * or {@code waitTimeout} expires.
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
            CompletionNotifier.Waiter waiter = notifier.registerWaiter(key);
            try {
                // Re-check after registering waiter to eliminate any lost-wakeup window.
                latest = store.claim(key, fingerprint, lease, ttl);
                if (!(latest instanceof ClaimResult.InProgress)) {
                    break;
                }
                long waitNanos = deadlineNanos - System.nanoTime();
                if (waitNanos <= 0L) {
                    break;
                }
                try {
                    waiter.future.get(waitNanos, TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    break;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException e) {
                    // Waiters are only ever completed with null.
                }
            } finally {
                notifier.unregisterWaiter(key, waiter);
            }
            latest = store.claim(key, fingerprint, lease, ttl);
        }
        observer.onWaitCompleted(key, Duration.ofNanos(Math.max(0L, System.nanoTime() - startNanos)), latest);
        recordClaimObservation(key, latest);
        return latest;
    }

    /**
     * Completes a claimed record on the caller's JDBC connection (for atomic commit with domain writes).
     * Remember to call {@link #notifyCompletion(IdempotencyKey)} after the transaction commits.
     */
    public void complete(
            Connection connection,
            IdempotencyKey key,
            UUID fenceToken,
            StoredResponse response,
            Duration ttl) {
        try {
            store.complete(connection, key, fenceToken, response, ttl);
            observer.onCompleted(key, response.status(), response.bodyLength());
        } catch (IdempotencyFenceLostException e) {
            observer.onFenceLost(key);
            throw e;
        }
    }

    /**
     * Completes a claimed record in its own short transaction and notifies waiting callers.
     */
    public void complete(
            IdempotencyKey key,
            UUID fenceToken,
            StoredResponse response,
            Duration ttl) {
        try {
            store.complete(key, fenceToken, response, ttl);
            observer.onCompleted(key, response.status(), response.bodyLength());
            notifier.notifyChange(key);
        } catch (IdempotencyFenceLostException e) {
            observer.onFenceLost(key);
            throw e;
        }
    }

    /**
     * Releases an {@code IN_PROGRESS} claim (fenced by {@code fenceToken}) and notifies waiting callers.
     */
    public boolean release(IdempotencyKey key, UUID fenceToken) {
        boolean released = store.release(key, fenceToken);
        if (released) {
            observer.onReleased(key);
            notifier.notifyChange(key);
        }
        return released;
    }

    public boolean extendLease(IdempotencyKey key, UUID fenceToken, Duration lease) {
        return store.extendLease(key, fenceToken, lease);
    }

    /**
     * Starts a periodic background lease heartbeat for long-running {@code NON_TRANSACTIONAL} handlers.
     * Close the returned handle as soon as the handler finishes (or completes/releases).
     */
    public AutoCloseable startLeaseHeartbeat(IdempotencyKey key, UUID fenceToken, Duration lease) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fenceToken, "fenceToken");
        Objects.requireNonNull(lease, "lease");
        ScheduledExecutorService exec = this.maintenanceExecutor;
        if (exec == null || closed.get()) {
            return () -> {};
        }
        long periodMillis = Math.max(100L, lease.toMillis() / 3L);
        AtomicBoolean stopped = new AtomicBoolean();
        final ScheduledFuture<?>[] holder = new ScheduledFuture<?>[1];
        holder[0] = exec.scheduleAtFixedRate(
                () -> {
                    if (stopped.get() || closed.get()) {
                        return;
                    }
                    try {
                        boolean extended = store.extendLease(key, fenceToken, lease);
                        if (!extended) {
                            stopped.set(true);
                            ScheduledFuture<?> f = holder[0];
                            if (f != null) {
                                f.cancel(false);
                            }
                        }
                    } catch (RuntimeException e) {
                        LOG.debug("Lease heartbeat failed for {}: {}", key, e.getMessage());
                    }
                },
                periodMillis,
                periodMillis,
                TimeUnit.MILLISECONDS);
        return () -> {
            if (stopped.compareAndSet(false, true)) {
                ScheduledFuture<?> f = holder[0];
                if (f != null) {
                    f.cancel(false);
                }
            }
        };
    }

    public KvitteringAdmin admin() {
        return admin;
    }

    public void notifyCompletion(IdempotencyKey key) {
        notifier.notifyChange(key);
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
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                conn.setAutoCommit(false);
                StoredResponse response = action.run(conn);
                store.complete(conn, key, claimed.fenceToken(), response, ttl);
                conn.commit();
                committed = true;
                notifier.notifyChange(key);
                return new ExecutionOutcome(response, false);
            } catch (Exception e) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    e.addSuppressed(suppressed);
                }
                if (e instanceof RuntimeException runtime) {
                    throw runtime;
                }
                throw new KvitteringException("Idempotent action failed for " + key, e);
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is returning to pool
                }
            }
        } catch (SQLException e) {
            throw new KvitteringException("Database error during idempotent execution for " + key, e);
        } finally {
            if (!committed) {
                try {
                    release(key, claimed.fenceToken());
                } catch (RuntimeException releaseFailure) {
                    LOG.warn("Failed to release idempotency claim {} after rollback: {}", key, releaseFailure.getMessage());
                }
            }
        }
    }

    public int sweepExpired() {
        return sweepExpired(sweepBatchSize);
    }

    public int sweepExpired(int batchSize) {
        int deleted = store.sweepExpired(batchSize);
        if (deleted > 0) {
            observer.onSwept(deleted);
        }
        return deleted;
    }

    public Optional<IdempotencyRecord> inspect(IdempotencyKey key) {
        return store.inspect(key);
    }

    public KvitteringHealth health() {
        try {
            long inProgress = store.countInProgress();
            long expiredInProgress = store.countExpiredInProgress();
            boolean listenOk = notifier.isConnected();
            KvitteringHealth.Status status =
                    listenOk ? KvitteringHealth.Status.UP : KvitteringHealth.Status.DEGRADED;
            return new KvitteringHealth(status, inProgress, expiredInProgress, listenOk);
        } catch (RuntimeException e) {
            return new KvitteringHealth(KvitteringHealth.Status.DOWN, -1, -1, false);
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
                deleted = store.sweepExpired(sweepBatchSize);
                total += deleted;
            } while (deleted == sweepBatchSize && !closed.get());
            if (total > 0) {
                observer.onSwept(total);
                LOG.debug("Swept {} expired idempotency records", total);
            }
        } catch (RuntimeException e) {
            LOG.warn("Failed to sweep expired idempotency records: {}", e.getMessage());
        }
    }

    private void recordClaimObservation(IdempotencyKey key, ClaimResult result) {
        if (result instanceof ClaimResult.Claimed claimed) {
            observer.onClaimed(key, claimed.attempt());
        } else if (result instanceof ClaimResult.Completed) {
            observer.onReplayed(key);
        } else if (result instanceof ClaimResult.InProgress) {
            observer.onConflict(key);
        } else if (result instanceof ClaimResult.FingerprintMismatch) {
            observer.onFingerprintMismatch(key);
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            ScheduledFuture<?> task = this.sweepTask;
            if (task != null) {
                task.cancel(false);
            }
            ScheduledExecutorService exec = this.maintenanceExecutor;
            if (exec != null) {
                exec.shutdownNow();
            }
            notifier.close();
        }
    }

    public static final class Builder {
        private final DataSource dataSource;
        private @Nullable DataSource notificationDataSource;
        private String schema = KvitteringSchema.DEFAULT_NAME;
        private Clock clock = Clock.systemUTC();
        private Duration defaultTtl = DEFAULT_TTL;
        private Duration leaseDuration = DEFAULT_LEASE_DURATION;
        private Duration defaultWaitTimeout = DEFAULT_WAIT_TIMEOUT;
        private Duration sweepInterval = DEFAULT_SWEEP_INTERVAL;
        private int sweepBatchSize = DEFAULT_SWEEP_BATCH_SIZE;
        private int compressionThresholdBytes = DEFAULT_COMPRESSION_THRESHOLD_BYTES;
        private int maxResponseBodyBytes = DEFAULT_MAX_RESPONSE_BODY_BYTES;
        private String notifyChannel = DEFAULT_NOTIFY_CHANNEL;
        private boolean enableListenNotify = true;
        private boolean autoMigrate = true;
        private boolean verifySchema = true;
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

        public Builder sweepBatchSize(int sweepBatchSize) {
            if (sweepBatchSize <= 0) {
                throw new IllegalArgumentException("sweepBatchSize must be positive");
            }
            this.sweepBatchSize = sweepBatchSize;
            return this;
        }

        /** Set to {@code 0} to disable GZIP compression of stored response bodies. */
        public Builder compressionThresholdBytes(int bytes) {
            if (bytes < 0) {
                throw new IllegalArgumentException("compressionThresholdBytes must not be negative");
            }
            this.compressionThresholdBytes = bytes;
            return this;
        }

        public Builder maxResponseBodyBytes(int bytes) {
            if (bytes <= 0) {
                throw new IllegalArgumentException("maxResponseBodyBytes must be positive");
            }
            this.maxResponseBodyBytes = bytes;
            return this;
        }

        public Builder notifyChannel(String channel) {
            this.notifyChannel = CompletionNotifier.requireValidChannel(channel);
            return this;
        }

        public Builder enableListenNotify(boolean enabled) {
            this.enableListenNotify = enabled;
            return this;
        }

        /**
         * Optional dedicated DataSource for the persistent {@code LISTEN} connection so it does not occupy a
         * slot from the application's main pool.
         */
        public Builder notificationDataSource(@Nullable DataSource notificationDataSource) {
            this.notificationDataSource = notificationDataSource;
            return this;
        }

        public Builder autoMigrate(boolean autoMigrate) {
            this.autoMigrate = autoMigrate;
            return this;
        }

        /**
         * When {@code autoMigrate} is {@code false} (e.g. Flyway or Liquibase manages migrations), verifies at
         * startup that {@code <schema>.schema_version} exists and is compatible. Defaults to {@code true}.
         */
        public Builder verifySchema(boolean verifySchema) {
            this.verifySchema = verifySchema;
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
