package io.github.khopland.kvittering;

/** Controls how completion of an idempotency record interacts with database transactions. */
public enum IdempotencyMode {
    /**
     * Runs the handler inside a database transaction and writes the completed receipt on the same JDBC connection
     * before commit, guaranteeing atomicity between domain writes and receipt storage.
     */
    TRANSACTIONAL,
    /**
     * Does not open a database transaction around the handler (avoiding holding a connection during external I/O)
     * and stores the completed receipt in a short transaction after the handler finishes.
     */
    NON_TRANSACTIONAL
}
