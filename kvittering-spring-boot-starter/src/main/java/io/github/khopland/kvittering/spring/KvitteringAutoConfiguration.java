package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.KvitteringAdmin;
import io.github.khopland.kvittering.KvitteringObserver;
import java.lang.reflect.Method;
import java.time.Clock;
import java.util.List;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.StaticMethodMatcherPointcutAdvisor;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/** Spring Boot 4 auto-configuration for Kvittering core and {@link Idempotent} Spring MVC support. */
@AutoConfiguration(
        afterName = {
            "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration",
            "org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration",
            "org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration",
            "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration",
            "org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration",
            "org.springframework.boot.liquibase.autoconfigure.LiquibaseAutoConfiguration",
            "org.springframework.boot.autoconfigure.liquibase.LiquibaseAutoConfiguration",
            "org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration",
            "org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration",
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
                .verifySchema(properties.verifySchema())
                .defaultTtl(properties.defaultTtl())
                .leaseDuration(properties.leaseDuration())
                .defaultWaitTimeout(properties.defaultWaitTimeout())
                .sweepInterval(properties.sweepInterval())
                .sweepBatchSize(properties.sweepBatchSize())
                .compressionThresholdBytes(properties.compressionThresholdBytes())
                .maxResponseBodyBytes(properties.maxResponseBodyBytes())
                .notifyChannel(properties.notifyChannel())
                .enableListenNotify(properties.enableListenNotify())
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
    @ConditionalOnClass(name = "tools.jackson.databind.ObjectMapper")
    static class JacksonSerializerConfiguration {
        @Bean
        @ConditionalOnMissingBean
        ResponseBodySerializer kvitteringJacksonResponseBodySerializer(
                ObjectProvider<tools.jackson.databind.ObjectMapper> objectMapperProvider) {
            return new DefaultResponseBodySerializer(objectMapperProvider.getIfAvailable());
        }
    }

    @Bean
    @ConditionalOnMissingBean
    ResponseBodySerializer kvitteringFallbackResponseBodySerializer() {
        return new DefaultResponseBodySerializer(null);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @ConditionalOnClass(DispatcherServlet.class)
    static class WebMvcConfiguration {

        @Bean
        @ConditionalOnMissingBean
        KvitteringRequestFilter kvitteringRequestFilter(KvitteringProperties properties) {
            return new KvitteringRequestFilter(properties.maxRequestBodyBytes());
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
                    registry.addInterceptor(interceptor);
                }
            };
        }

        @Bean
        @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
        static Advisor kvitteringMethodAdvisor(
                ObjectProvider<Kvittering> kvitteringProvider,
                KvitteringProperties properties,
                BeanFactory beanFactory,
                ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
                ObjectProvider<ResponseBodySerializer> bodySerializerProvider,
                ObjectProvider<ResponseClassifier> responseClassifierProvider,
                ObjectProvider<HeaderFilter> headerFilterProvider) {
            org.aopalliance.intercept.MethodInterceptor lazyDelegate = new org.aopalliance.intercept.MethodInterceptor() {
                private volatile @Nullable KvitteringMethodInterceptor delegate;

                @Override
                public @Nullable Object invoke(
                        org.aopalliance.intercept.MethodInvocation invocation) throws Throwable {
                    KvitteringMethodInterceptor interceptor = this.delegate;
                    if (interceptor == null) {
                        PlatformTransactionManager txManager = transactionManagerProvider.getIfAvailable();
                        if (txManager == null) {
                            return invocation.proceed();
                        }
                        synchronized (this) {
                            interceptor = this.delegate;
                            if (interceptor == null) {
                                interceptor = new KvitteringMethodInterceptor(
                                        kvitteringProvider.getObject(),
                                        resolveDataSource(properties, beanFactory),
                                        txManager,
                                        bodySerializerProvider.getObject(),
                                        responseClassifierProvider.getObject(),
                                        headerFilterProvider.getObject());
                                this.delegate = interceptor;
                            }
                        }
                    }
                    return interceptor.invoke(invocation);
                }
            };
            StaticMethodMatcherPointcutAdvisor advisor = new StaticMethodMatcherPointcutAdvisor(lazyDelegate) {
                @Override
                public boolean matches(Method method, Class<?> targetClass) {
                    return AnnotatedElementUtils.hasAnnotation(method, Idempotent.class);
                }
            };
            // Run outside @Transactional (LOWEST_PRECEDENCE) so our transaction starts first and stays open
            // while serializing and committing the idempotency receipt on the same JDBC connection.
            advisor.setOrder(Ordered.LOWEST_PRECEDENCE - 100);
            return advisor;
        }

        @Bean
        KvitteringEndpointValidator kvitteringEndpointValidator(
                ObjectProvider<RequestMappingHandlerMapping> handlerMappings) {
            return new KvitteringEndpointValidator(handlerMappings);
        }

        @Bean
        @ConditionalOnMissingBean
        @ConditionalOnProperty(
                name = "kvittering.problem-details-enabled",
                havingValue = "true",
                matchIfMissing = true)
        KvitteringExceptionHandler kvitteringExceptionHandler(Kvittering kvittering) {
            return new KvitteringExceptionHandler(kvittering);
        }
    }
}
