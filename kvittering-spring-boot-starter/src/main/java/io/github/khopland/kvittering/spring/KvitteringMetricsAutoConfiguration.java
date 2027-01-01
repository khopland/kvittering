package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.micrometer.MicrometerKvitteringObserver;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/**
 * Registers {@link MicrometerKvitteringObserver} before {@link KvitteringAutoConfiguration} builds
 * {@link io.github.khopland.kvittering.Kvittering}.
 */
@AutoConfiguration(
        afterName = {
            "org.springframework.boot.micrometer.metrics.autoconfigure.MetricsAutoConfiguration",
            "org.springframework.boot.micrometer.metrics.autoconfigure.CompositeMeterRegistryAutoConfiguration"
        })
@ConditionalOnClass({MeterRegistry.class, MicrometerKvitteringObserver.class})
@ConditionalOnBean(MeterRegistry.class)
@ConditionalOnProperty(name = "kvittering.enabled", havingValue = "true", matchIfMissing = true)
public class KvitteringMetricsAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    MicrometerKvitteringObserver micrometerKvitteringObserver(MeterRegistry meterRegistry) {
        return new MicrometerKvitteringObserver(meterRegistry);
    }
}
