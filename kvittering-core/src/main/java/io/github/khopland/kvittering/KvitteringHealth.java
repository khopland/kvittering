package io.github.khopland.kvittering;

import java.util.Objects;

/** Health snapshot of the Kvittering Postgres store. */
public record KvitteringHealth(Status status, long inProgress, long expiredInProgress) {

    public enum Status {
        UP,
        DOWN
    }

    public KvitteringHealth {
        Objects.requireNonNull(status, "status");
    }
}
