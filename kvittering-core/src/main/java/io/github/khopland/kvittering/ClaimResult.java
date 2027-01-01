package io.github.khopland.kvittering;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Result of attempting to claim an {@link IdempotencyKey}. */
public sealed interface ClaimResult {

    /** This caller owns the key and must complete or release it using {@code fenceToken}. */
    record Claimed(UUID fenceToken, int attempt, Instant leaseUntil) implements ClaimResult {
        public Claimed {
            Objects.requireNonNull(fenceToken, "fenceToken");
            Objects.requireNonNull(leaseUntil, "leaseUntil");
        }
    }

    /** A previous request with the same key and fingerprint has already completed. */
    record Completed(StoredResponse response, Instant completedAt, Instant expiresAt) implements ClaimResult {
        public Completed {
            Objects.requireNonNull(response, "response");
            Objects.requireNonNull(completedAt, "completedAt");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }
    }

    /** Another request with the same key and fingerprint is currently running under a valid lease. */
    record InProgress(Instant startedAt, Instant leaseUntil, int attempt) implements ClaimResult {
        public InProgress {
            Objects.requireNonNull(startedAt, "startedAt");
            Objects.requireNonNull(leaseUntil, "leaseUntil");
        }
    }

    /** The key already exists with a different request fingerprint. */
    record FingerprintMismatch(RequestFingerprint existingFingerprint) implements ClaimResult {
        public FingerprintMismatch {
            Objects.requireNonNull(existingFingerprint, "existingFingerprint");
        }
    }
}
