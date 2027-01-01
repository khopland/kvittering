package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.KvitteringAdmin;
import io.github.khopland.kvittering.KvitteringObserver;
import java.time.Clock;
import java.util.List;
import javax.sql.DataSource;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.boot.webmvc.autoconfigure.WebMvcRegistrations;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Spring Boot 4 auto-configuration for Kvittering core and {@link Idempotent} Spring MVC support.
 */
@AutoConfiguration(
        beforeName = "org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration",
        afterName = {
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
            "org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration",
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
            "org.springframework.boot.liquibase.autoconfigure.LiquibaseAutoConfiguration",
            "io.github.khopland.kvittering.spring.KvitteringMetricsAutoConfiguration"
        })
@ConditionalOnBean(DataSource.class)
@ConditionalOnProperty(name = "kvittering.enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(KvitteringProperties.class)
public class KvitteringAutoConfiguration {

    static DataSource resolveDataSource(KvitteringProperties properties, BeanFactory beans) {
        String name = properties.dataSource();
        return name != null ? beans.getBean(name, DataSource.class) : beans.getBean(DataSource.class);
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @DependsOnDatabaseInitialization
    @ConditionalOnMissingBean
    Kvittering kvittering(
            KvitteringProperties properties,
            BeanFactory beanFactory,
            ObjectProvider<Clock> clockProvider,
            ObjectProvider<KvitteringObserver> observers) {
        DataSource dataSource = resolveDataSource(properties, beanFactory);
        List<KvitteringObserver> observerList = observers.orderedStream().toList();
        return Kvittering.builder(dataSource)
                .schema(properties.schema())
                .clock(clockProvider.getIfAvailable(Clock::systemUTC))
                .autoMigrate(properties.autoMigrate())
                .defaultTtl(properties.defaultTtl())
                .leaseDuration(properties.leaseDuration())
                .defaultWaitTimeout(properties.defaultWaitTimeout())
                .sweepInterval(properties.sweepInterval())
                .maxResponseBodyBytes(properties.maxResponseBodyBytes())
                .observer(KvitteringObserver.composite(observerList))
                .build();
    }

    @Bean
    @ConditionalOnMissingBean
    KvitteringAdmin kvitteringAdmin(Kvittering kvittering) {
        return kvittering.admin();
    }

    @Bean
    @ConditionalOnMissingBean
    ScopeResolver kvitteringScopeResolver() {
        return new DefaultScopeResolver();
    }

    @Bean
    @ConditionalOnMissingBean
    ResponseClassifier kvitteringResponseClassifier(KvitteringProperties properties) {
        return new DefaultResponseClassifier(properties.cacheClientErrors());
    }

    @Bean
    @ConditionalOnMissingBean
    HeaderFilter kvitteringHeaderFilter() {
        return new DefaultHeaderFilter();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass({DispatcherServlet.class, WebMvcRegistrations.class})
    static class WebMvcConfiguration {

        @Bean
        @ConditionalOnMissingBean
        KvitteringRequestFilter kvitteringRequestFilter(KvitteringProperties properties) {
            return new KvitteringRequestFilter(properties.header());
        }

        @Bean
        @ConditionalOnMissingBean
        KvitteringHandlerInterceptor kvitteringHandlerInterceptor(
                Kvittering kvittering,
                KvitteringProperties properties,
                ScopeResolver scopeResolver,
                ResponseClassifier responseClassifier,
                HeaderFilter headerFilter) {
            return new KvitteringHandlerInterceptor(
                    kvittering, properties, scopeResolver, responseClassifier, headerFilter);
        }

        @Bean
        WebMvcConfigurer kvitteringWebMvcConfigurer(KvitteringHandlerInterceptor interceptor) {
            return new WebMvcConfigurer() {
                @Override
                public void addInterceptors(InterceptorRegistry registry) {
                    // Run after auth/security interceptors so rejected requests are never cached or bypassed.
                    registry.addInterceptor(interceptor).order(Ordered.LOWEST_PRECEDENCE);
                }
            };
        }

        @Bean
        @ConditionalOnMissingBean(WebMvcRegistrations.class)
        WebMvcRegistrations kvitteringWebMvcRegistrations(
                ObjectProvider<Kvittering> kvitteringProvider,
                ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
                ObjectProvider<ResponseClassifier> responseClassifierProvider,
                ObjectProvider<HeaderFilter> headerFilterProvider,
                KvitteringProperties properties,
                BeanFactory beanFactory) {
            return new WebMvcRegistrations() {
                @Override
                public RequestMappingHandlerAdapter getRequestMappingHandlerAdapter() {
                    return new KvitteringHandlerAdapter(
                            kvitteringProvider,
                            transactionManagerProvider,
                            responseClassifierProvider,
                            headerFilterProvider,
                            resolveDataSource(properties, beanFactory));
                }
            };
        }

        @Bean
        KvitteringEndpointValidator kvitteringEndpointValidator(
                ObjectProvider<RequestMappingHandlerMapping> handlerMappings,
                ObjectProvider<RequestMappingHandlerAdapter> handlerAdapters,
                ObjectProvider<PlatformTransactionManager> transactionManagers) {
            return new KvitteringEndpointValidator(handlerMappings, handlerAdapters, transactionManagers);
        }

        @Bean
        @ConditionalOnMissingBean
        KvitteringExceptionHandler kvitteringExceptionHandler(Kvittering kvittering) {
            return new KvitteringExceptionHandler(kvittering);
        }
    }
}
