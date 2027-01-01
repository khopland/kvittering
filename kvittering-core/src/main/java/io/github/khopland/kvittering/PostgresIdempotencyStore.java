package io.github.khopland.kvittering;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;

/**
 * Plain-SQL Postgres implementation of idempotency record persistence with lease fencing.
 */
public final class PostgresIdempotencyStore {

    private static final int MAX_CLAIM_RETRIES = 6;

    private final DataSource dataSource;
    private final Clock clock;
    private final int compressionThresholdBytes;
    private final int maxResponseBodyBytes;

    private final String insertClaimSql;
    private final String selectRecordSql;
    private final String takeoverExpiredLeaseSql;
    private final String reclaimExpiredCompletedSql;
    private final String completeRecordSql;
    private final String releaseRecordSql;
    private final String extendLeaseSql;
    private final String sweepExpiredSql;
    private final String countInProgressSql;
    private final String countExpiredInProgressSql;
    private final String listInProgressSql;
    private final String listExpiredInProgressSql;
    private final String listRecentSql;
    private final String forceUnlockRecordSql;
    private final String forceDeleteRecordSql;

    PostgresIdempotencyStore(
            DataSource dataSource,
            String schema,
            Clock clock,
            int compressionThresholdBytes,
            int maxResponseBodyBytes) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.compressionThresholdBytes = compressionThresholdBytes;
        this.maxResponseBodyBytes = maxResponseBodyBytes;

        String validSchema = KvitteringSchema.requireValidSchema(schema);
        this.insertClaimSql = SqlLoader.load("sql/insert_claim.sql", validSchema);
        this.selectRecordSql = SqlLoader.load("sql/select_record.sql", validSchema);
        this.takeoverExpiredLeaseSql = SqlLoader.load("sql/takeover_expired_lease.sql", validSchema);
        this.reclaimExpiredCompletedSql = SqlLoader.load("sql/reclaim_expired_completed.sql", validSchema);
        this.completeRecordSql = SqlLoader.load("sql/complete_record.sql", validSchema);
        this.releaseRecordSql = SqlLoader.load("sql/release_record.sql", validSchema);
        this.extendLeaseSql = SqlLoader.load("sql/extend_lease.sql", validSchema);
        this.sweepExpiredSql = SqlLoader.load("sql/sweep_expired.sql", validSchema);
        this.countInProgressSql = SqlLoader.load("sql/count_in_progress.sql", validSchema);
        this.countExpiredInProgressSql = SqlLoader.load("sql/count_expired_in_progress.sql", validSchema);
        this.listInProgressSql = SqlLoader.load("sql/list_in_progress.sql", validSchema);
        this.listExpiredInProgressSql = SqlLoader.load("sql/list_expired_in_progress.sql", validSchema);
        this.listRecentSql = SqlLoader.load("sql/list_recent.sql", validSchema);
        this.forceUnlockRecordSql = SqlLoader.load("sql/force_unlock_record.sql", validSchema);
        this.forceDeleteRecordSql = SqlLoader.load("sql/force_delete_record.sql", validSchema);
    }

    /**
     * Attempts to claim {@code key} in its own short committed transaction so concurrent nodes immediately
     * observe {@code IN_PROGRESS}.
     */
    public ClaimResult claim(
            IdempotencyKey key,
            RequestFingerprint fingerprint,
            Duration leaseDuration,
            Duration ttl) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fingerprint, "fingerprint");
        requirePositive(leaseDuration, "leaseDuration");
        requirePositive(ttl, "ttl");

        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                conn.setAutoCommit(true);
                for (int attempt = 0; attempt < MAX_CLAIM_RETRIES; attempt++) {
                    Instant now = clock.instant();
                    Instant leaseUntil = now.plus(leaseDuration);
                    Instant provisionalExpiresAt = now.plus(ttl);
                    UUID newFence = UUID.randomUUID();

                    if (tryInsertClaim(conn, key, newFence, fingerprint, now, leaseUntil, provisionalExpiresAt)) {
                        return new ClaimResult.Claimed(newFence, 1, leaseUntil);
                    }

                    Optional<IdempotencyRecord> existingOpt = selectRecord(conn, key);
                    if (existingOpt.isEmpty()) {
                        // Row was released or swept concurrently; retry insert.
                        continue;
                    }
                    IdempotencyRecord existing = existingOpt.get();

                    if (existing.status() == IdempotencyRecord.Status.COMPLETED) {
                        if (!existing.expiresAt().isAfter(now)) {
                            // Expired completed record: atomically reclaim for fresh execution.
                            if (tryReclaimExpiredCompleted(
                                    conn,
                                    key,
                                    existing.fenceToken(),
                                    newFence,
                                    fingerprint,
                                    now,
                                    leaseUntil,
                                    provisionalExpiresAt)) {
                                return new ClaimResult.Claimed(newFence, 1, leaseUntil);
                            }
                            continue;
                        }
                        if (!fingerprint.matches(existing.requestFingerprint())) {
                            return new ClaimResult.FingerprintMismatch(existing.requestFingerprint());
                        }
                        StoredResponse response = existing.response();
                        Instant completedAt = existing.completedAt();
                        if (response == null || completedAt == null) {
                            throw new IllegalStateException("COMPLETED record is missing response for " + key);
                        }
                        return new ClaimResult.Completed(response, completedAt, existing.expiresAt());
                    }

                    // Status is IN_PROGRESS
                    if (!fingerprint.matches(existing.requestFingerprint())) {
                        return new ClaimResult.FingerprintMismatch(existing.requestFingerprint());
                    }
                    Instant existingLease = existing.leaseUntil();
                    if (existingLease != null && !existingLease.isAfter(now)) {
                        // Expired lease (crashed node): atomically take over with a new fence token.
                        if (tryTakeoverExpiredLease(
                                conn,
                                key,
                                existing.fenceToken(),
                                newFence,
                                now,
                                leaseUntil,
                                provisionalExpiresAt)) {
                            return new ClaimResult.Claimed(newFence, existing.attempt() + 1, leaseUntil);
                        }
                        continue;
                    }
                    return new ClaimResult.InProgress(
                            existing.startedAt(),
                            existingLease != null ? existingLease : leaseUntil,
                            existing.attempt());
                }
                throw new KvitteringException("Exceeded claim retry limit under high contention for " + key);
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is returning to pool
                }
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to claim idempotency key " + key, e);
        }
    }

    /**
     * Marks a claimed key as {@code COMPLETED} on the caller's JDBC connection so the receipt commits
     * atomically with domain writes.
     *
     * @throws IdempotencyFenceLostException if the lease was lost or released before commit
     * @throws ResponseTooLargeException if the response body exceeds {@code maxResponseBodyBytes}
     */
    public void complete(
            Connection conn,
            IdempotencyKey key,
            UUID fenceToken,
            StoredResponse response,
            Duration ttl) {
        Objects.requireNonNull(conn, "conn");
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fenceToken, "fenceToken");
        Objects.requireNonNull(response, "response");
        requirePositive(ttl, "ttl");

        if (response.bodyLength() > maxResponseBodyBytes) {
            throw new ResponseTooLargeException(response.bodyLength(), maxResponseBodyBytes);
        }

        Instant now = clock.instant();
        Instant expiresAt = now.plus(ttl);
        BodyCodec.EncodedBody encoded = BodyCodec.encode(response.body(), compressionThresholdBytes);
        String headersJson = HeaderJson.encode(response.headers());

        try (PreparedStatement ps = conn.prepareStatement(completeRecordSql)) {
            ps.setShort(1, (short) response.status());
            ps.setString(2, response.contentType());
            ps.setString(3, headersJson);
            ps.setBytes(4, encoded.bytes);
            ps.setString(5, encoded.encoding);
            ps.setObject(6, toUtc(now));
            ps.setObject(7, toUtc(expiresAt));
            ps.setString(8, key.scope());
            ps.setString(9, key.key());
            ps.setObject(10, fenceToken);

            int updated = ps.executeUpdate();
            if (updated != 1) {
                throw new IdempotencyFenceLostException(key, fenceToken);
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to complete idempotency key " + key, e);
        }
    }

    /**
     * Marks a claimed key as {@code COMPLETED} using a short connection from the configured DataSource.
     */
    public void complete(IdempotencyKey key, UUID fenceToken, StoredResponse response, Duration ttl) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                conn.setAutoCommit(true);
                complete(conn, key, fenceToken, response, ttl);
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is returning to pool
                }
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to obtain connection to complete " + key, e);
        }
    }

    /**
     * Deletes an {@code IN_PROGRESS} claim fenced by {@code fenceToken} so clients can retry with the same key.
     *
     * @return {@code true} if the row was deleted, {@code false} if the fence was already lost or completed
     */
    public boolean release(IdempotencyKey key, UUID fenceToken) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fenceToken, "fenceToken");
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                conn.setAutoCommit(true);
                try (PreparedStatement ps = conn.prepareStatement(releaseRecordSql)) {
                    ps.setString(1, key.scope());
                    ps.setString(2, key.key());
                    ps.setObject(3, fenceToken);
                    return ps.executeUpdate() == 1;
                }
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is returning to pool
                }
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to release idempotency key " + key, e);
        }
    }

    /**
     * Extends {@code lease_until} for a long-running {@code IN_PROGRESS} request fenced by {@code fenceToken}.
     */
    public boolean extendLease(IdempotencyKey key, UUID fenceToken, Duration leaseDuration) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fenceToken, "fenceToken");
        requirePositive(leaseDuration, "leaseDuration");
        Instant newLeaseUntil = clock.instant().plus(leaseDuration);
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                conn.setAutoCommit(true);
                try (PreparedStatement ps = conn.prepareStatement(extendLeaseSql)) {
                    ps.setObject(1, toUtc(newLeaseUntil));
                    ps.setString(2, key.scope());
                    ps.setString(3, key.key());
                    ps.setObject(4, fenceToken);
                    return ps.executeUpdate() == 1;
                }
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is returning to pool
                }
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to extend lease for idempotency key " + key, e);
        }
    }

    /**
     * Deletes up to {@code batchSize} expired {@code COMPLETED} rows and returns how many were removed.
     */
    public int sweepExpired(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                conn.setAutoCommit(true);
                try (PreparedStatement ps = conn.prepareStatement(sweepExpiredSql)) {
                    ps.setObject(1, toUtc(now));
                    ps.setInt(2, batchSize);
                    return ps.executeUpdate();
                }
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is returning to pool
                }
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to sweep expired idempotency records", e);
        }
    }

    public Optional<IdempotencyRecord> inspect(IdempotencyKey key) {
        Objects.requireNonNull(key, "key");
        try (Connection conn = dataSource.getConnection()) {
            return selectRecord(conn, key);
        } catch (SQLException e) {
            throw new KvitteringException("Failed to inspect idempotency key " + key, e);
        }
    }

    public long countInProgress() {
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(countInProgressSql);
                ResultSet rs = ps.executeQuery()) {
            return rs.next() ? rs.getLong("cnt") : 0L;
        } catch (SQLException e) {
            throw new KvitteringException("Failed to count IN_PROGRESS records", e);
        }
    }

    public long countExpiredInProgress() {
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(countExpiredInProgressSql)) {
            ps.setObject(1, toUtc(now));
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("cnt") : 0L;
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to count expired IN_PROGRESS records", e);
        }
    }

    public List<IdempotencyRecord> listInProgress(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(listInProgressSql)) {
            ps.setInt(1, limit);
            return readRows(ps);
        } catch (SQLException e) {
            throw new KvitteringException("Failed to list IN_PROGRESS records", e);
        }
    }

    public List<IdempotencyRecord> listExpiredInProgress(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        Instant now = clock.instant();
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(listExpiredInProgressSql)) {
            ps.setObject(1, toUtc(now));
            ps.setInt(2, limit);
            return readRows(ps);
        } catch (SQLException e) {
            throw new KvitteringException("Failed to list expired IN_PROGRESS records", e);
        }
    }

    public List<IdempotencyRecord> listRecent(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
        try (Connection conn = dataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(listRecentSql)) {
            ps.setInt(1, limit);
            return readRows(ps);
        } catch (SQLException e) {
            throw new KvitteringException("Failed to list recent idempotency records", e);
        }
    }

    public boolean forceUnlock(IdempotencyKey key) {
        Objects.requireNonNull(key, "key");
        return executeSingleKeyDelete(forceUnlockRecordSql, key, "force-unlock");
    }

    public boolean forceDelete(IdempotencyKey key) {
        Objects.requireNonNull(key, "key");
        return executeSingleKeyDelete(forceDeleteRecordSql, key, "delete");
    }

    private boolean executeSingleKeyDelete(String sql, IdempotencyKey key, String verb) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                conn.setAutoCommit(true);
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, key.scope());
                    ps.setString(2, key.key());
                    return ps.executeUpdate() == 1;
                }
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                    // Connection is returning to pool
                }
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to " + verb + " idempotency key " + key, e);
        }
    }

    private List<IdempotencyRecord> readRows(PreparedStatement ps) throws SQLException {
        java.util.ArrayList<IdempotencyRecord> rows = new java.util.ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(mapRow(rs));
            }
        }
        return List.copyOf(rows);
    }

    private boolean tryInsertClaim(
            Connection conn,
            IdempotencyKey key,
            UUID fenceToken,
            RequestFingerprint fingerprint,
            Instant now,
            Instant leaseUntil,
            Instant expiresAt)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(insertClaimSql)) {
            ps.setString(1, key.scope());
            ps.setString(2, key.key());
            ps.setObject(3, fenceToken);
            ps.setBytes(4, fingerprint.toBytes());
            ps.setObject(5, toUtc(now));
            ps.setObject(6, toUtc(now));
            ps.setObject(7, toUtc(leaseUntil));
            ps.setObject(8, toUtc(expiresAt));
            return ps.executeUpdate() == 1;
        }
    }

    private boolean tryTakeoverExpiredLease(
            Connection conn,
            IdempotencyKey key,
            UUID expectedFence,
            UUID newFence,
            Instant now,
            Instant leaseUntil,
            Instant expiresAt)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(takeoverExpiredLeaseSql)) {
            ps.setObject(1, newFence);
            ps.setObject(2, toUtc(now));
            ps.setObject(3, toUtc(leaseUntil));
            ps.setObject(4, toUtc(expiresAt));
            ps.setString(5, key.scope());
            ps.setString(6, key.key());
            ps.setObject(7, expectedFence);
            ps.setObject(8, toUtc(now));
            return ps.executeUpdate() == 1;
        }
    }

    private boolean tryReclaimExpiredCompleted(
            Connection conn,
            IdempotencyKey key,
            UUID expectedFence,
            UUID newFence,
            RequestFingerprint fingerprint,
            Instant now,
            Instant leaseUntil,
            Instant expiresAt)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(reclaimExpiredCompletedSql)) {
            ps.setObject(1, newFence);
            ps.setBytes(2, fingerprint.toBytes());
            ps.setObject(3, toUtc(now));
            ps.setObject(4, toUtc(now));
            ps.setObject(5, toUtc(leaseUntil));
            ps.setObject(6, toUtc(expiresAt));
            ps.setString(7, key.scope());
            ps.setString(8, key.key());
            ps.setObject(9, expectedFence);
            ps.setObject(10, toUtc(now));
            return ps.executeUpdate() == 1;
        }
    }

    private Optional<IdempotencyRecord> selectRecord(Connection conn, IdempotencyKey key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(selectRecordSql)) {
            ps.setString(1, key.scope());
            ps.setString(2, key.key());
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(mapRow(rs));
            }
        }
    }

    private IdempotencyRecord mapRow(ResultSet rs) throws SQLException {
        IdempotencyKey key = new IdempotencyKey(rs.getString("scope"), rs.getString("idempotency_key"));
        IdempotencyRecord.Status status = IdempotencyRecord.Status.valueOf(rs.getString("status"));
        UUID fenceToken = rs.getObject("fence_token", UUID.class);
        int attempt = rs.getInt("attempt");
        RequestFingerprint fingerprint = RequestFingerprint.ofBytes(rs.getBytes("request_fingerprint"));
        Instant createdAt = requireInstant(rs, "created_at");
        Instant startedAt = requireInstant(rs, "started_at");
        @Nullable Instant leaseUntil = optionalInstant(rs, "lease_until");
        @Nullable Instant completedAt = optionalInstant(rs, "completed_at");
        Instant expiresAt = requireInstant(rs, "expires_at");

        @Nullable StoredResponse response = null;
        if (status == IdempotencyRecord.Status.COMPLETED) {
            int httpStatus = rs.getShort("http_status");
            @Nullable String contentType = rs.getString("content_type");
            List<StoredHeader> headers = HeaderJson.decode(rs.getString("response_headers"));
            byte[] rawBytes = rs.getBytes("response_body");
            String encoding = rs.getString("body_encoding");
            byte[] decodedBody = rawBytes == null ? new byte[0] : BodyCodec.decode(rawBytes, encoding);
            response = new StoredResponse(httpStatus, contentType, headers, decodedBody);
        }

        return new IdempotencyRecord(
                key,
                status,
                fenceToken,
                attempt,
                fingerprint,
                response,
                createdAt,
                startedAt,
                leaseUntil,
                completedAt,
                expiresAt);
    }

    private static OffsetDateTime toUtc(Instant instant) {
        return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant requireInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime odt = rs.getObject(column, OffsetDateTime.class);
        if (odt == null) {
            throw new IllegalStateException("Expected non-null timestamp in column '" + column + "'");
        }
        return odt.toInstant();
    }

    private static @Nullable Instant optionalInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime odt = rs.getObject(column, OffsetDateTime.class);
        return odt == null ? null : odt.toInstant();
    }

    private static void requirePositive(Duration duration, String name) {
        Objects.requireNonNull(duration, name);
        if (duration.isZero() || duration.isNegative()) {
            throw new IllegalArgumentException(name + " must be positive: " + duration);
        }
    }
}
