package io.github.khopland.kvittering;

/** What to do when a duplicate request arrives while the first request is still {@code IN_PROGRESS}. */
public enum OnConcurrent {
    /** Immediately reject with 409 Conflict (IETF draft default). */
    CONFLICT,
    /** Park the request waiting on Postgres LISTEN/NOTIFY until completion or timeout, then replay or return 409. */
    WAIT
}
