package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.IdempotencyMode;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.StoredHeader;
import io.github.khopland.kvittering.StoredResponse;
import java.sql.Connection;
import java.util.List;
import java.util.Objects;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.mvc.method.annotation.ServletInvocableHandlerMethod;
import org.springframework.web.util.ContentCachingResponseWrapper;
import org.springframework.web.util.WebUtils;

/**
 * Wraps Spring MVC's {@link ServletInvocableHandlerMethod#invokeAndHandle} inside a database transaction
 * for {@link IdempotencyMode#TRANSACTIONAL} endpoints so domain writes and the exact bytes/status/headers
 * produced by Spring MVC commit atomically on the same JDBC connection.
 */
final class KvitteringInvocableHandlerMethod extends ServletInvocableHandlerMethod {

    private final ObjectProvider<Kvittering> kvitteringProvider;
    private final ObjectProvider<PlatformTransactionManager> transactionManagerProvider;
    private final ObjectProvider<ResponseClassifier> responseClassifierProvider;
    private final ObjectProvider<HeaderFilter> headerFilterProvider;
    private final DataSource dataSource;

    KvitteringInvocableHandlerMethod(
            HandlerMethod handlerMethod,
            ObjectProvider<Kvittering> kvitteringProvider,
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider,
            ObjectProvider<ResponseClassifier> responseClassifierProvider,
            ObjectProvider<HeaderFilter> headerFilterProvider,
            DataSource dataSource) {
        super(handlerMethod);
        this.kvitteringProvider = kvitteringProvider;
        this.transactionManagerProvider = transactionManagerProvider;
        this.responseClassifierProvider = responseClassifierProvider;
        this.headerFilterProvider = headerFilterProvider;
        this.dataSource = dataSource;
    }

    @Override
    public void invokeAndHandle(
            ServletWebRequest webRequest,
            ModelAndViewContainer mavContainer,
            @Nullable Object... providedArgs)
            throws Exception {
        Object attr = webRequest.getRequest().getAttribute(ActiveClaim.REQUEST_ATTRIBUTE);
        if (!(attr instanceof ActiveClaim claim)) {
            super.invokeAndHandle(webRequest, mavContainer, providedArgs);
            return;
        }
        claim.markHandlerInvoked();
        if (claim.mode() != IdempotencyMode.TRANSACTIONAL) {
            super.invokeAndHandle(webRequest, mavContainer, providedArgs);
            return;
        }

        PlatformTransactionManager txManager = transactionManagerProvider.getIfAvailable();
        if (txManager == null) {
            throw new IllegalStateException(
                    "@Idempotent in TRANSACTIONAL mode requires a PlatformTransactionManager bean");
        }

        Kvittering kvittering = kvitteringProvider.getObject();
        ResponseClassifier classifier = responseClassifierProvider.getObject();
        HeaderFilter headerFilter = headerFilterProvider.getObject();

        StoredResponse[] committedReceipt = new StoredResponse[1];
        boolean[] released = new boolean[1];

        try {
            new TransactionTemplate(txManager).executeWithoutResult(tx -> {
                if (!TransactionSynchronizationManager.hasResource(dataSource)) {
                    throw new IllegalStateException(
                            "PlatformTransactionManager does not manage Kvittering's DataSource; "
                                    + "configure kvittering.data-source to match the transactional DataSource "
                                    + "or use IdempotencyMode.NON_TRANSACTIONAL");
                }

                try {
                    super.invokeAndHandle(webRequest, mavContainer, providedArgs);
                } catch (Exception e) {
                    throw new WrappedCheckedException(e);
                }

                if (!mavContainer.isRequestHandled() || webRequest.getRequest().isAsyncStarted()) {
                    throw new IllegalStateException(
                            "@Idempotent in TRANSACTIONAL mode requires a synchronous HTTP response body "
                                    + "(views and async dispatches are not supported)");
                }

                jakarta.servlet.http.HttpServletResponse rawRes = Objects.requireNonNull(
                        webRequest.getResponse(), "Expected HttpServletResponse for @Idempotent request");
                ContentCachingResponseWrapper res = Objects.requireNonNull(
                        WebUtils.getNativeResponse(rawRes, ContentCachingResponseWrapper.class),
                        "Expected ContentCachingResponseWrapper for @Idempotent request");

                if (classifier.classify(res.getStatus()) != ResponseClassifier.Decision.STORE) {
                    tx.setRollbackOnly();
                    released[0] = true;
                    return;
                }

                List<StoredHeader> addedHeaders = claim.collectAddedHeaders(res, headerFilter);
                StoredResponse stored = new StoredResponse(
                        res.getStatus(), res.getContentType(), addedHeaders, res.getContentAsByteArray());

                Connection conn = DataSourceUtils.getConnection(dataSource);
                try {
                    kvittering.complete(conn, claim.key(), claim.fenceToken(), stored, claim.ttl());
                    committedReceipt[0] = stored;
                } catch (RuntimeException e) {
                    // Clear the uncommitted handler response so @ExceptionHandler writes a clean error response.
                    res.reset();
                    throw e;
                } finally {
                    DataSourceUtils.releaseConnection(conn, dataSource);
                }
            });
        } catch (WrappedCheckedException wrapped) {
            throw wrapped.checkedCause();
        }

        if (committedReceipt[0] != null) {
            claim.markHandled();
            kvittering.recordCompleted(claim.key(), committedReceipt[0].status(), committedReceipt[0].bodyLength());
        } else if (released[0]) {
            if (claim.markHandled()) {
                kvittering.release(claim.key(), claim.fenceToken());
            }
        }
    }

    private static final class WrappedCheckedException extends RuntimeException {
        private final Exception checked;

        WrappedCheckedException(Exception cause) {
            super(null, cause, false, false);
            this.checked = cause;
        }

        Exception checkedCause() {
            return checked;
        }

        @Override
        public synchronized @Nullable Throwable getCause() {
            return checked;
        }
    }
}
