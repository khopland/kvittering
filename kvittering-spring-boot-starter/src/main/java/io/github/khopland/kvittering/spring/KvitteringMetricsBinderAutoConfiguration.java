package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.micrometer.KvitteringMetricsBinder;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;

/** Registers {@link KvitteringMetricsBinder} gauges once {@link Kvittering} and {@link MeterRegistry} exist. */
@AutoConfiguration(after = KvitteringAutoConfiguration.class)
@ConditionalOnClass({MeterRegistry.class, KvitteringMetricsBinder.class})
@ConditionalOnBean({Kvittering.class, MeterRegistry.class})
@ConditionalOnProperty(name = "kvittering.enabled", havingValue = "true", matchIfMissing = true)
public class KvitteringMetricsBinderAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    KvitteringMetricsBinder kvitteringMetricsBinder(Kvittering kvittering) {
        return new KvitteringMetricsBinder(kvittering);
    }
}
