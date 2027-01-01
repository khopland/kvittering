package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.Kvittering;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.context.annotation.Bean;

/** Registers Actuator health indicator when {@code spring-boot-health} is on the classpath. */
@AutoConfiguration(after = KvitteringAutoConfiguration.class)
@ConditionalOnClass(AbstractHealthIndicator.class)
@ConditionalOnBean(Kvittering.class)
@ConditionalOnProperty(name = "management.health.kvittering.enabled", havingValue = "true", matchIfMissing = true)
public class KvitteringHealthAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    KvitteringHealthIndicator kvitteringHealthIndicator(Kvittering kvittering) {
        return new KvitteringHealthIndicator(kvittering);
    }
}
