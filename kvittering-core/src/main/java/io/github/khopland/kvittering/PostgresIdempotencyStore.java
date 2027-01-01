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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;

/**
 * Plain-SQL Postgres store for idempotency records with lease fencing.
 */
final class PostgresIdempotencyStore {

    private static final int MAX_CLAIM_RETRIES = 6;

    @FunctionalInterface
    private interface SqlFunction<T> {
        T apply(Connection conn) throws SQLException;
    }

    private final DataSource dataSource;
    private final Clock clock;
    private final int maxResponseBodyBytes;

    private final String insertClaimSql;
    private final String selectRecordSql;
    private final String reclaimRecordSql;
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
            int maxResponseBodyBytes) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.maxResponseBodyBytes = maxResponseBodyBytes;

        String validSchema = KvitteringSchema.requireValidSchema(schema);
        this.insertClaimSql = SqlLoader.load("sql/insert_claim.sql", validSchema);
        this.selectRecordSql = SqlLoader.load("sql/select_record.sql", validSchema);
        this.reclaimRecordSql = SqlLoader.load("sql/reclaim_record.sql", validSchema);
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

    ClaimResult claim(
            IdempotencyKey key,
            RequestFingerprint fingerprint,
            Duration leaseDuration,
            Duration ttl) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fingerprint, "fingerprint");
        requirePositive(leaseDuration, "leaseDuration");
        requirePositive(ttl, "ttl");

        return withAutoCommit("claim " + key, conn -> {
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
                    continue;
                }
                IdempotencyRecord existing = existingOpt.get();

                if (existing.status() == IdempotencyRecord.Status.COMPLETED) {
                    if (!existing.expiresAt().isAfter(now)) {
                        if (tryReclaim(conn, key, existing.fenceToken(), newFence, 1, true,
                                fingerprint, now, leaseUntil, provisionalExpiresAt)) {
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
                Instant existingLease = existing.leaseUntil();
                boolean leaseExpired = existingLease != null && !existingLease.isAfter(now);
                boolean ttlExpired = !existing.expiresAt().isAfter(now);

                // Orphaned IN_PROGRESS row past both lease and TTL: treat as fresh reclaim (even with new fingerprint).
                if (leaseExpired && ttlExpired) {
                    if (tryReclaim(conn, key, existing.fenceToken(), newFence, 1, true,
                            fingerprint, now, leaseUntil, provisionalExpiresAt)) {
                        return new ClaimResult.Claimed(newFence, 1, leaseUntil);
                    }
                    continue;
                }

                if (!fingerprint.matches(existing.requestFingerprint())) {
                    return new ClaimResult.FingerprintMismatch(existing.requestFingerprint());
                }
                if (leaseExpired) {
                    int nextAttempt = existing.attempt() + 1;
                    if (tryReclaim(conn, key, existing.fenceToken(), newFence, nextAttempt, false,
                            fingerprint, now, leaseUntil, provisionalExpiresAt)) {
                        return new ClaimResult.Claimed(newFence, nextAttempt, leaseUntil);
                    }
                    continue;
                }
                return new ClaimResult.InProgress(
                        existing.startedAt(),
                        existingLease != null ? existingLease : leaseUntil,
                        existing.attempt());
            }
            throw new KvitteringException("Exceeded claim retry limit under high contention for " + key);
        });
    }

    void complete(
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
        String encodedHeaders = HeaderCodec.encode(response.headers());

        try (PreparedStatement ps = conn.prepareStatement(completeRecordSql)) {
            ps.setShort(1, (short) response.status());
            ps.setString(2, response.contentType());
            ps.setString(3, encodedHeaders);
            ps.setBytes(4, response.body());
            ps.setObject(5, toUtc(now));
            ps.setObject(6, toUtc(expiresAt));
            ps.setString(7, key.scope());
            ps.setString(8, key.key());
            ps.setObject(9, fenceToken);

            int updated = ps.executeUpdate();
            if (updated != 1) {
                throw new IdempotencyFenceLostException(key, fenceToken);
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to complete idempotency key " + key, e);
        }
    }

    void complete(IdempotencyKey key, UUID fenceToken, StoredResponse response, Duration ttl) {
        withAutoCommit("complete " + key, conn -> {
            complete(conn, key, fenceToken, response, ttl);
            return Boolean.TRUE;
        });
    }

    boolean release(IdempotencyKey key, UUID fenceToken) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fenceToken, "fenceToken");
        return withAutoCommit("release " + key, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(releaseRecordSql)) {
                ps.setString(1, key.scope());
                ps.setString(2, key.key());
                ps.setObject(3, fenceToken);
                return ps.executeUpdate() == 1;
            }
        });
    }

    boolean extendLease(IdempotencyKey key, UUID fenceToken, Duration leaseDuration) {
        Objects.requireNonNull(key, "key");
        Objects.requireNonNull(fenceToken, "fenceToken");
        requirePositive(leaseDuration, "leaseDuration");
        Instant newLeaseUntil = clock.instant().plus(leaseDuration);
        return withAutoCommit("extend lease for " + key, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(extendLeaseSql)) {
                ps.setObject(1, toUtc(newLeaseUntil));
                ps.setString(2, key.scope());
                ps.setString(3, key.key());
                ps.setObject(4, fenceToken);
                return ps.executeUpdate() == 1;
            }
        });
    }

    int sweepExpired(int batchSize) {
        if (batchSize <= 0) {
            throw new IllegalArgumentException("batchSize must be positive");
        }
        Instant now = clock.instant();
        OffsetDateTime utcNow = toUtc(now);
        return withAutoCommit("sweep expired records", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sweepExpiredSql)) {
                ps.setObject(1, utcNow);
                ps.setObject(2, utcNow);
                ps.setInt(3, batchSize);
                ps.setObject(4, utcNow);
                ps.setObject(5, utcNow);
                return ps.executeUpdate();
            }
        });
    }

    Optional<IdempotencyRecord> inspect(IdempotencyKey key) {
        Objects.requireNonNull(key, "key");
        return withAutoCommit("inspect " + key, conn -> selectRecord(conn, key));
    }

    long countInProgress() {
        return withAutoCommit("count IN_PROGRESS records", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(countInProgressSql);
                    ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("cnt") : 0L;
            }
        });
    }

    long countExpiredInProgress() {
        Instant now = clock.instant();
        return withAutoCommit("count expired IN_PROGRESS records", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(countExpiredInProgressSql)) {
                ps.setObject(1, toUtc(now));
                try (ResultSet rs = ps.executeQuery()) {
                    return rs.next() ? rs.getLong("cnt") : 0L;
                }
            }
        });
    }

    List<IdempotencySummary> listInProgress(int limit) {
        requirePositiveLimit(limit);
        return withAutoCommit("list IN_PROGRESS records", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(listInProgressSql)) {
                ps.setInt(1, limit);
                return readSummaries(ps);
            }
        });
    }

    List<IdempotencySummary> listExpiredInProgress(int limit) {
        requirePositiveLimit(limit);
        Instant now = clock.instant();
        return withAutoCommit("list expired IN_PROGRESS records", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(listExpiredInProgressSql)) {
                ps.setObject(1, toUtc(now));
                ps.setInt(2, limit);
                return readSummaries(ps);
            }
        });
    }

    List<IdempotencySummary> listRecent(int limit) {
        requirePositiveLimit(limit);
        return withAutoCommit("list recent records", conn -> {
            try (PreparedStatement ps = conn.prepareStatement(listRecentSql)) {
                ps.setInt(1, limit);
                return readSummaries(ps);
            }
        });
    }

    boolean forceUnlock(IdempotencyKey key) {
        Objects.requireNonNull(key, "key");
        return executeSingleKeyDelete(forceUnlockRecordSql, key, "force-unlock");
    }

    boolean forceDelete(IdempotencyKey key) {
        Objects.requireNonNull(key, "key");
        return executeSingleKeyDelete(forceDeleteRecordSql, key, "delete");
    }

    private boolean executeSingleKeyDelete(String sql, IdempotencyKey key, String verb) {
        return withAutoCommit(verb + " " + key, conn -> {
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, key.scope());
                ps.setString(2, key.key());
                return ps.executeUpdate() == 1;
            }
        });
    }

    private <T> T withAutoCommit(String action, SqlFunction<T> fn) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            try {
                if (!originalAutoCommit) {
                    conn.setAutoCommit(true);
                }
                return fn.apply(conn);
            } finally {
                if (!originalAutoCommit) {
                    try {
                        conn.setAutoCommit(false);
                    } catch (SQLException ignored) {
                        // Connection is returning to pool
                    }
                }
            }
        } catch (SQLException e) {
            throw new KvitteringException("Failed to " + action, e);
        }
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

    private boolean tryReclaim(
            Connection conn,
            IdempotencyKey key,
            UUID expectedFence,
            UUID newFence,
            int nextAttempt,
            boolean resetCreatedAt,
            RequestFingerprint fingerprint,
            Instant now,
            Instant leaseUntil,
            Instant expiresAt)
            throws SQLException {
        OffsetDateTime utcNow = toUtc(now);
        try (PreparedStatement ps = conn.prepareStatement(reclaimRecordSql)) {
            ps.setObject(1, newFence);
            ps.setInt(2, nextAttempt);
            ps.setBytes(3, fingerprint.toBytes());
            ps.setBoolean(4, resetCreatedAt);
            ps.setObject(5, utcNow);
            ps.setObject(6, utcNow);
            ps.setObject(7, toUtc(leaseUntil));
            ps.setObject(8, toUtc(expiresAt));
            ps.setString(9, key.scope());
            ps.setString(10, key.key());
            ps.setObject(11, expectedFence);
            ps.setObject(12, utcNow);
            ps.setObject(13, utcNow);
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
            List<StoredHeader> headers = HeaderCodec.decode(rs.getString("response_headers"));
            byte[] rawBytes = rs.getBytes("response_body");
            byte[] body = rawBytes == null ? new byte[0] : rawBytes;
            response = new StoredResponse(httpStatus, contentType, headers, body);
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

    private List<IdempotencySummary> readSummaries(PreparedStatement ps) throws SQLException {
        List<IdempotencySummary> rows = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                IdempotencyKey key = new IdempotencyKey(rs.getString("scope"), rs.getString("idempotency_key"));
                IdempotencyRecord.Status status = IdempotencyRecord.Status.valueOf(rs.getString("status"));
                UUID fenceToken = rs.getObject("fence_token", UUID.class);
                int attempt = rs.getInt("attempt");
                short rawStatus = rs.getShort("http_status");
                @Nullable Integer httpStatus = rs.wasNull() ? null : (int) rawStatus;
                rows.add(new IdempotencySummary(
                        key,
                        status,
                        fenceToken,
                        attempt,
                        httpStatus,
                        requireInstant(rs, "created_at"),
                        requireInstant(rs, "started_at"),
                        optionalInstant(rs, "lease_until"),
                        optionalInstant(rs, "completed_at"),
                        requireInstant(rs, "expires_at")));
            }
        }
        return List.copyOf(rows);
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

    private static void requirePositiveLimit(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive");
        }
    }
}
