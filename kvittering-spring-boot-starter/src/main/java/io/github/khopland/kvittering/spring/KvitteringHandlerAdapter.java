package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.Kvittering;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.ServletInvocableHandlerMethod;

/**
 * {@link RequestMappingHandlerAdapter} subclass that wraps {@link Idempotent} endpoints in
 * {@link KvitteringInvocableHandlerMethod} while leaving all non-idempotent endpoints completely untouched.
 */
public final class KvitteringHandlerAdapter extends RequestMappingHandlerAdapter {

    private final ObjectProvider<Kvittering> kvitteringProvider;
    private final ObjectProvider<PlatformTransactionManager> transactionManagerProvider;
    private final ObjectProvider<ResponseClassifier> responseClassifierProvider;
    private final ObjectProvider<HeaderFilter> headerFilterProvider;
    private final DataSource dataSource;

    public KvitteringHandlerAdapter(
            ObjectProvider<Kvittering> kvitteringProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            ObjectProvider<ResponseClassifier> responseClassifierProvider,
            ObjectProvider<HeaderFilter> headerFilterProvider,
            DataSource dataSource) {
        this.kvitteringProvider = kvitteringProvider;
        this.transactionManagerProvider = transactionManagerProvider;
        this.responseClassifierProvider = responseClassifierProvider;
        this.headerFilterProvider = headerFilterProvider;
        this.dataSource = dataSource;
    }

    @Override
    protected ServletInvocableHandlerMethod createInvocableHandlerMethod(HandlerMethod handlerMethod) {
        if (AnnotatedElementUtils.hasAnnotation(handlerMethod.getMethod(), Idempotent.class)) {
            return new KvitteringInvocableHandlerMethod(
                    handlerMethod,
                    kvitteringProvider,
                    transactionManagerProvider,
                    responseClassifierProvider,
                    headerFilterProvider,
                    dataSource);
        }
        return super.createInvocableHandlerMethod(handlerMethod);
    }
}
