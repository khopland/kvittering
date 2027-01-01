package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.KvitteringHealth;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;

/** Spring Boot Actuator health indicator for Kvittering. */
public final class KvitteringHealthIndicator extends AbstractHealthIndicator {

    private final Kvittering kvittering;

    public KvitteringHealthIndicator(Kvittering kvittering) {
        super("Kvittering health check failed");
        this.kvittering = kvittering;
    }

    @Override
    protected void doHealthCheck(Health.Builder builder) {
        KvitteringHealth health = kvittering.health();
        switch (health.status()) {
            case UP -> builder.up();
            case DEGRADED -> builder.status("DEGRADED");
            case DOWN -> builder.down();
        }
        builder.withDetail("inProgress", health.inProgress())
                .withDetail("expiredInProgress", health.expiredInProgress())
                .withDetail("listenConnected", health.listenConnected());
    }
}
