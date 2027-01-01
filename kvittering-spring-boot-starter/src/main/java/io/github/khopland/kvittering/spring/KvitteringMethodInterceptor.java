package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.IdempotencyMode;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.StoredHeader;
import io.github.khopland.kvittering.StoredResponse;
import jakarta.servlet.http.HttpServletResponse;
import java.lang.reflect.Method;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.jspecify.annotations.Nullable;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.ResponseStatus;

/**
 * Spring AOP {@link MethodInterceptor} that wraps {@link Idempotent} controller methods in
 * {@link IdempotencyMode#TRANSACTIONAL} mode so domain writes and receipt completion commit atomically on
 * the same JDBC connection.
 */
public final class KvitteringMethodInterceptor implements MethodInterceptor {

    private final Kvittering kvittering;
    private final DataSource dataSource;
    private final TransactionTemplate transactionTemplate;
    private final ResponseBodySerializer bodySerializer;
    private final ResponseClassifier responseClassifier;
    private final HeaderFilter headerFilter;

    public KvitteringMethodInterceptor(
            Kvittering kvittering,
            DataSource dataSource,
            PlatformTransactionManager transactionManager,
            ResponseBodySerializer bodySerializer,
            ResponseClassifier responseClassifier,
            HeaderFilter headerFilter) {
        this.kvittering = Objects.requireNonNull(kvittering, "kvittering");
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.transactionTemplate = new TransactionTemplate(Objects.requireNonNull(transactionManager, "transactionManager"));
        this.bodySerializer = Objects.requireNonNull(bodySerializer, "bodySerializer");
        this.responseClassifier = Objects.requireNonNull(responseClassifier, "responseClassifier");
        this.headerFilter = Objects.requireNonNull(headerFilter, "headerFilter");
    }

    @Override
    public @Nullable Object invoke(MethodInvocation invocation) throws Throwable {
        ActiveClaim claim = ActiveClaim.current();
        if (claim == null || claim.mode() != IdempotencyMode.TRANSACTIONAL) {
            return invocation.proceed();
        }

        AtomicBoolean storedReceipt = new AtomicBoolean();
        AtomicBoolean shouldRelease = new AtomicBoolean();

        try {
            Object result = transactionTemplate.execute(status -> {
                Object returnValue;
                try {
                    returnValue = invocation.proceed();
                } catch (Throwable t) {
                    throw new InvocationFailure(t);
                }

                StoredResponse stored = buildStoredResponse(invocation.getMethod(), returnValue, claim.response());
                if (responseClassifier.classify(stored.status()) == ResponseClassifier.Decision.STORE) {
                    Connection conn = DataSourceUtils.getConnection(dataSource);
                    try {
                        kvittering.complete(conn, claim.key(), claim.fenceToken(), stored, claim.ttl());
                        storedReceipt.set(true);
                    } finally {
                        DataSourceUtils.releaseConnection(conn, dataSource);
                    }
                } else {
                    shouldRelease.set(true);
                }
                return returnValue;
            });

            if (storedReceipt.get()) {
                claim.markHandled();
                kvittering.notifyCompletion(claim.key());
            } else if (shouldRelease.get()) {
                claim.markHandled();
                kvittering.release(claim.key(), claim.fenceToken());
            }
            return result;
        } catch (InvocationFailure failure) {
            // Transaction already rolled back; release the IN_PROGRESS claim immediately for safe retry.
            if (claim.markHandled()) {
                kvittering.release(claim.key(), claim.fenceToken());
            }
            throw failure.getCause();
        } catch (RuntimeException e) {
            // Includes IdempotencyFenceLostException, ResponseTooLargeException, or DB commit failures.
            // Transaction already rolled back; release only if we still own the fence.
            if (claim.markHandled()) {
                try {
                    kvittering.release(claim.key(), claim.fenceToken());
                } catch (RuntimeException suppressed) {
                    e.addSuppressed(suppressed);
                }
            }
            throw e;
        }
    }

    private StoredResponse buildStoredResponse(
            Method method, @Nullable Object returnValue, HttpServletResponse servletResponse) {
        int status;
        @Nullable Object body;
        @Nullable String explicitContentType = servletResponse.getContentType();
        List<StoredHeader> headers = new ArrayList<>();

        // Capture safe headers already written directly to HttpServletResponse during handler execution.
        for (String name : servletResponse.getHeaderNames()) {
            if (!headerFilter.shouldStore(name)) {
                continue;
            }
            for (String value : servletResponse.getHeaders(name)) {
                headers.add(new StoredHeader(name, value));
            }
        }

        if (returnValue instanceof ResponseEntity<?> entity) {
            status = entity.getStatusCode().value();
            body = entity.getBody();
            HttpHeaders entityHeaders = entity.getHeaders();
            MediaType ct = entityHeaders.getContentType();
            if (ct != null) {
                explicitContentType = ct.toString();
            }
            entityHeaders.forEach((name, values) -> {
                if (headerFilter.shouldStore(name)) {
                    for (String value : values) {
                        headers.add(new StoredHeader(name, value));
                    }
                }
            });
        } else {
            status = resolveStatus(method, servletResponse);
            body = returnValue;
        }

        ResponseBodySerializer.SerializedBody serialized = bodySerializer.serialize(body, explicitContentType);
        return new StoredResponse(status, serialized.contentType(), headers, serialized.bytes());
    }

    private static int resolveStatus(Method method, HttpServletResponse servletResponse) {
        ResponseStatus responseStatus = AnnotatedElementUtils.findMergedAnnotation(method, ResponseStatus.class);
        if (responseStatus != null) {
            return responseStatus.code().value();
        }
        int current = servletResponse.getStatus();
        return current > 0 ? current : 200;
    }

    private static final class InvocationFailure extends RuntimeException {
        InvocationFailure(Throwable cause) {
            super(cause);
        }

        @Override
        public synchronized Throwable getCause() {
            Throwable cause = super.getCause();
            return cause != null ? cause : this;
        }
    }
}
