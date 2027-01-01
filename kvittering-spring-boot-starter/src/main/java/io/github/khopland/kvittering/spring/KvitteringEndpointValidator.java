package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.IdempotencyMode;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletionStage;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.context.request.async.WebAsyncTask;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerAdapter;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Fails fast on startup when {@link Idempotent} is misconfigured:
 *
 * <ul>
 *   <li>Safe HTTP methods ({@code GET}, {@code HEAD}, {@code OPTIONS}, {@code TRACE}) or un-restricted {@code @RequestMapping}
 *   <li>Async or streaming return types ({@code CompletableFuture}, {@code Callable}, {@code DeferredResult},
 *       {@code SseEmitter}, {@code StreamingResponseBody}, etc.)
 *   <li>Invalid {@code ttl} or {@code waitTimeout} duration strings
 *   <li>{@link IdempotencyMode#TRANSACTIONAL} endpoints when no {@link PlatformTransactionManager} is configured
 *       or when a custom {@code WebMvcRegistrations} bypassed {@link KvitteringHandlerAdapter}
 * </ul>
 */
public final class KvitteringEndpointValidator implements SmartInitializingSingleton {

    private static final Set<RequestMethod> SAFE_METHODS = EnumSet.of(
            RequestMethod.GET, RequestMethod.HEAD, RequestMethod.OPTIONS, RequestMethod.TRACE);

    private static final Set<Class<?>> UNSUPPORTED_RETURN_TYPES = Set.of(
            CompletionStage.class,
            Callable.class,
            DeferredResult.class,
            WebAsyncTask.class,
            ResponseBodyEmitter.class,
            StreamingResponseBody.class);

    private final ObjectProvider<RequestMappingHandlerMapping> handlerMappings;
    private final ObjectProvider<RequestMappingHandlerAdapter> handlerAdapters;
    private final ObjectProvider<PlatformTransactionManager> transactionManagers;

    public KvitteringEndpointValidator(
            ObjectProvider<RequestMappingHandlerMapping> handlerMappings,
            ObjectProvider<RequestMappingHandlerAdapter> handlerAdapters,
            ObjectProvider<PlatformTransactionManager> transactionManagers) {
        this.handlerMappings = handlerMappings;
        this.handlerAdapters = handlerAdapters;
        this.transactionManagers = transactionManagers;
    }

    @Override
    public void afterSingletonsInstantiated() {
        boolean hasTransactionalEndpoint = false;
        for (RequestMappingHandlerMapping handlerMapping : handlerMappings) {
            for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : handlerMapping.getHandlerMethods().entrySet()) {
                HandlerMethod handlerMethod = entry.getValue();
                Method method = handlerMethod.getMethod();
                Idempotent annotation = AnnotatedElementUtils.findMergedAnnotation(method, Idempotent.class);
                if (annotation == null) {
                    continue;
                }
                String label = handlerMethod.getBeanType().getSimpleName() + "#" + method.getName();

                Set<RequestMethod> methods = entry.getKey().getMethodsCondition().getMethods();
                if (methods.isEmpty()) {
                    throw new IllegalStateException(
                            "@Idempotent requires an explicit mutating HTTP method (e.g. @PostMapping), "
                                    + "not unrestricted @RequestMapping ("
                                    + label
                                    + ")");
                }
                for (RequestMethod httpMethod : methods) {
                    if (SAFE_METHODS.contains(httpMethod)) {
                        throw new IllegalStateException(
                                "@Idempotent must not be used on safe HTTP method "
                                        + httpMethod
                                        + " ("
                                        + label
                                        + ")");
                    }
                }

                validateReturnType(method.getReturnType(), label);
                validateDuration(annotation.ttl(), "ttl", label);
                validateDuration(annotation.waitTimeout(), "waitTimeout", label);

                if (annotation.mode() == IdempotencyMode.TRANSACTIONAL) {
                    hasTransactionalEndpoint = true;
                }
            }
        }

        if (hasTransactionalEndpoint) {
            if (transactionManagers.getIfAvailable() == null) {
                throw new IllegalStateException(
                        "@Idempotent in TRANSACTIONAL mode requires a PlatformTransactionManager bean "
                                + "(configure a transaction manager or use mode = IdempotencyMode.NON_TRANSACTIONAL)");
            }
            boolean hasKvitteringAdapter = handlerAdapters.stream()
                    .anyMatch(KvitteringHandlerAdapter.class::isInstance);
            if (!hasKvitteringAdapter) {
                throw new IllegalStateException(
                        "@Idempotent in TRANSACTIONAL mode requires KvitteringHandlerAdapter, but another "
                                + "WebMvcRegistrations bean overrode RequestMappingHandlerAdapter. "
                                + "Return KvitteringHandlerAdapter from your WebMvcRegistrations or use "
                                + "IdempotencyMode.NON_TRANSACTIONAL.");
            }
        }
    }

    private static void validateReturnType(Class<?> returnType, String label) {
        for (Class<?> unsupported : UNSUPPORTED_RETURN_TYPES) {
            if (unsupported.isAssignableFrom(returnType)) {
                throw new IllegalStateException(
                        "@Idempotent does not support async or streaming return type "
                                + returnType.getSimpleName()
                                + " ("
                                + label
                                + ")");
            }
        }
    }

    private static void validateDuration(String raw, String attr, String label) {
        if (raw.isBlank()) {
            return;
        }
        try {
            Duration parsed = KvitteringHandlerInterceptor.parseDuration(raw, Duration.ZERO);
            if (parsed.isZero() || parsed.isNegative()) {
                throw new IllegalStateException(
                        "@Idempotent " + attr + " must be positive: '" + raw + "' (" + label + ")");
            }
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException(
                    "Invalid @Idempotent " + attr + " duration '" + raw + "' (" + label + ")", e);
        }
    }
}
