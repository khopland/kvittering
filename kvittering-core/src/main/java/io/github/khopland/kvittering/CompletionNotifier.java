package io.github.khopland.kvittering;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HexFormat;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Coordinates cross-node wakeups for {@link OnConcurrent#WAIT} using one Postgres {@code LISTEN}
 * connection and best-effort {@code pg_notify}.
 *
 * <p>Payloads are truncated SHA-256 hashes of {@code (scope, key)} so no user/key material ever travels
 * over the notification channel.
 */
final class CompletionNotifier implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(CompletionNotifier.class);
    private static final Pattern CHANNEL_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final HexFormat HEX = HexFormat.of();
    private static final int POLL_TIMEOUT_MILLIS = 250;
    private static final long RECONNECT_BACKOFF_MILLIS = 1_000;

    private final DataSource notifyDataSource;
    private final DataSource listenDataSource;
    private final String channel;
    private final boolean enabled;
    private final ConcurrentHashMap<String, ConcurrentHashMap<Long, CompletableFuture<Void>>> waiters =
            new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong waiterIds =
            new java.util.concurrent.atomic.AtomicLong();

    static final class Waiter {
        final long id;
        final CompletableFuture<Void> future;

        Waiter(long id, CompletableFuture<Void> future) {
            this.id = id;
            this.future = future;
        }
    }
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile boolean connected;
    private final Thread listenerThread;

    CompletionNotifier(
            DataSource notifyDataSource,
            DataSource listenDataSource,
            String channel,
            boolean enabled) {
        this.notifyDataSource = Objects.requireNonNull(notifyDataSource, "notifyDataSource");
        this.listenDataSource = Objects.requireNonNull(listenDataSource, "listenDataSource");
        this.channel = requireValidChannel(channel);
        this.enabled = enabled;
        this.listenerThread = Thread.ofPlatform()
                .daemon(true)
                .name("kvittering-pg-listener")
                .unstarted(this::listenLoop);
    }

    static String requireValidChannel(String channel) {
        Objects.requireNonNull(channel, "channel");
        if (!CHANNEL_PATTERN.matcher(channel).matches()) {
            throw new IllegalArgumentException(
                    "Invalid Postgres LISTEN/NOTIFY channel (must match " + CHANNEL_PATTERN + "): " + channel);
        }
        return channel;
    }

    void start() {
        if (enabled && !closed.get()) {
            listenerThread.start();
        }
    }

    boolean isConnected() {
        return !enabled || connected;
    }

    Waiter registerWaiter(IdempotencyKey key) {
        String digest = digestKey(key);
        long id = waiterIds.incrementAndGet();
        CompletableFuture<Void> future = new CompletableFuture<>();
        waiters.compute(digest, (k, map) -> {
            ConcurrentHashMap<Long, CompletableFuture<Void>> target =
                    map != null ? map : new ConcurrentHashMap<>();
            target.put(id, future);
            return target;
        });
        return new Waiter(id, future);
    }

    void unregisterWaiter(IdempotencyKey key, Waiter waiter) {
        String digest = digestKey(key);
        waiters.computeIfPresent(digest, (k, map) -> {
            map.remove(waiter.id);
            return map.isEmpty() ? null : map;
        });
    }

    void notifyChange(IdempotencyKey key) {
        String digest = digestKey(key);
        wakeLocalWaiters(digest);
        if (!enabled || closed.get()) {
            return;
        }
        try (Connection conn = notifyDataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT pg_notify(?, ?)")) {
            ps.setString(1, channel);
            ps.setString(2, digest);
            ps.execute();
        } catch (SQLException e) {
            LOG.debug("Best-effort pg_notify failed on channel '{}': {}", channel, e.getMessage());
        }
    }

    private void wakeLocalWaiters(String digest) {
        ConcurrentHashMap<Long, CompletableFuture<Void>> map = waiters.remove(digest);
        if (map != null) {
            for (CompletableFuture<Void> future : map.values()) {
                future.complete(null);
            }
        }
    }

    private void wakeAllWaiters() {
        for (String digest : waiters.keySet()) {
            wakeLocalWaiters(digest);
        }
    }

    private void listenLoop() {
        while (!closed.get()) {
            try (Connection conn = listenDataSource.getConnection()) {
                PGConnection pgConn = conn.unwrap(PGConnection.class);
                try (Statement stmt = conn.createStatement()) {
                    stmt.execute("LISTEN " + channel);
                }
                connected = true;
                // Wake any waiters that registered while we were reconnecting so they re-check Postgres.
                wakeAllWaiters();
                while (!closed.get()) {
                    PGNotification[] notifications = pgConn.getNotifications(POLL_TIMEOUT_MILLIS);
                    if (notifications != null) {
                        for (PGNotification notification : notifications) {
                            String payload = notification.getParameter();
                            if (payload != null && !payload.isEmpty()) {
                                wakeLocalWaiters(payload);
                            }
                        }
                    }
                }
            } catch (SQLException e) {
                connected = false;
                if (!closed.get()) {
                    LOG.debug("LISTEN loop on '{}' disconnected: {}", channel, e.getMessage());
                    sleepQuietly(RECONNECT_BACKOFF_MILLIS);
                }
            }
        }
        connected = false;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String digestKey(IdempotencyKey key) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(key.scope().getBytes(StandardCharsets.UTF_8));
            md.update((byte) 0);
            md.update(key.key().getBytes(StandardCharsets.UTF_8));
            byte[] full = md.digest();
            // 16 bytes -> 32 hex chars (128 bits of collision resistance, compact ASCII payload)
            return HEX.formatHex(full, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            connected = false;
            wakeAllWaiters();
            listenerThread.interrupt();
            if (listenerThread.isAlive()) {
                try {
                    listenerThread.join(1_000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
