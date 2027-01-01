package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.KvitteringSchema;
import java.time.Duration;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Configuration properties for Kvittering under {@code kvittering.*}. */
@ConfigurationProperties(prefix = "kvittering")
public record KvitteringProperties(
        @DefaultValue("true") boolean enabled,
        @DefaultValue(KvitteringSchema.DEFAULT_NAME) String schema,
        @DefaultValue("true") boolean autoMigrate,
        @DefaultValue("true") boolean verifySchema,
        @DefaultValue("Idempotency-Key") String header,
        @DefaultValue("Idempotency-Replayed") String replayHeader,
        @DefaultValue("24h") Duration defaultTtl,
        @DefaultValue("30s") Duration leaseDuration,
        @DefaultValue("5s") Duration defaultWaitTimeout,
        @DefaultValue("5m") Duration sweepInterval,
        @DefaultValue("500") int sweepBatchSize,
        @DefaultValue("4096") int compressionThresholdBytes,
        @DefaultValue("1048576") int maxResponseBodyBytes,
        @DefaultValue("1048576") int maxRequestBodyBytes,
        @DefaultValue(Kvittering.DEFAULT_NOTIFY_CHANNEL) String notifyChannel,
        @DefaultValue("true") boolean enableListenNotify,
        @DefaultValue("false") boolean cacheClientErrors,
        @DefaultValue("true") boolean problemDetailsEnabled,
        @Nullable String dataSource) {}
