package io.github.khopland.kvittering;

import java.util.Objects;

/** Health snapshot of the Kvittering store and notification listener. */
public record KvitteringHealth(Status status, long inProgress, long expiredInProgress, boolean listenConnected) {

    public enum Status {
        UP,
        DEGRADED,
        DOWN
    }

    public KvitteringHealth {
        Objects.requireNonNull(status, "status");
    }
}
