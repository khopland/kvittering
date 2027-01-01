package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.ClaimResult;
import io.github.khopland.kvittering.FingerprintMismatchException;
import io.github.khopland.kvittering.IdempotencyConflictException;
import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.IdempotencyMode;
import io.github.khopland.kvittering.InvalidIdempotencyKeyException;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.RequestFingerprint;
import io.github.khopland.kvittering.ResponseTooLargeException;
import io.github.khopland.kvittering.StoredHeader;
import io.github.khopland.kvittering.StoredResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.MediaType;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.ContentCachingResponseWrapper;
import org.springframework.web.util.WebUtils;

/**
 * Spring MVC {@link HandlerInterceptor} registered at {@code Ordered.LOWEST_PRECEDENCE} so auth/security
 * interceptors run first. Performs Phase 1 claiming and immediate replay before {@code @RequestBody} binding,
 * and handles completion/cleanup in {@link #afterCompletion}.
 */
public final class KvitteringHandlerInterceptor implements HandlerInterceptor {

    private static final Logger LOG = LoggerFactory.getLogger(KvitteringHandlerInterceptor.class);
    private static final Object NO_ANNOTATION = new Object();

    private final Kvittering kvittering;
    private final KvitteringProperties properties;
    private final ScopeResolver scopeResolver;
    private final ResponseClassifier responseClassifier;
    private final HeaderFilter headerFilter;
    private final ConcurrentHashMap<Method, Object> annotationCache = new ConcurrentHashMap<>();

    public KvitteringHandlerInterceptor(
            Kvittering kvittering,
            KvitteringProperties properties,
            ScopeResolver scopeResolver,
            ResponseClassifier responseClassifier,
            HeaderFilter headerFilter) {
        this.kvittering = Objects.requireNonNull(kvittering, "kvittering");
        this.properties = Objects.requireNonNull(properties, "properties");
        this.scopeResolver = Objects.requireNonNull(scopeResolver, "scopeResolver");
        this.responseClassifier = Objects.requireNonNull(responseClassifier, "responseClassifier");
        this.headerFilter = Objects.requireNonNull(headerFilter, "headerFilter");
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }
        Idempotent annotation = findAnnotation(handlerMethod.getMethod());
        if (annotation == null) {
            return true;
        }

        String headerName = properties.header();
        @Nullable String rawKey = readSingleHeader(request, headerName);
        if (rawKey == null) {
            if (annotation.required()) {
                throw new InvalidIdempotencyKeyException(headerName + " header is required");
            }
            return true;
        }

        rejectUnsupportedContentType(request);

        String parsedKey = IdempotencyKey.parseHeader(rawKey);
        String scope = scopeResolver.resolve(request, handlerMethod, annotation.scope());
        IdempotencyKey key = IdempotencyKey.of(scope, parsedKey);

        byte[] body = extractRequestBody(request);
        RequestFingerprint fingerprint = computeFingerprint(request, body, annotation.fingerprintHeaders());

        Duration ttl = parseDuration(annotation.ttl(), properties.defaultTtl());
        Duration waitTimeout = parseDuration(annotation.waitTimeout(), properties.defaultWaitTimeout());

        ClaimResult result = kvittering.claimOrWait(
                key,
                fingerprint,
                properties.leaseDuration(),
                ttl,
                annotation.onConcurrent(),
                waitTimeout);

        if (result instanceof ClaimResult.Completed completed) {
            writeReplay(response, completed.response());
            return false;
        }
        if (result instanceof ClaimResult.FingerprintMismatch) {
            throw new FingerprintMismatchException(key);
        }
        if (result instanceof ClaimResult.InProgress inProgress) {
            throw new IdempotencyConflictException(key, inProgress.leaseUntil());
        }

        ClaimResult.Claimed claimed = (ClaimResult.Claimed) result;
        @Nullable AutoCloseable heartbeat = annotation.mode() == IdempotencyMode.NON_TRANSACTIONAL
                ? kvittering.startLeaseHeartbeat(key, claimed.fenceToken(), properties.leaseDuration())
                : null;
        ActiveClaim activeClaim =
                new ActiveClaim(key, claimed.fenceToken(), ttl, annotation.mode(), response, heartbeat);
        request.setAttribute(ActiveClaim.REQUEST_ATTRIBUTE, activeClaim);
        return true;
    }

    @Override
    public void afterCompletion(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler,
            @Nullable Exception ex) {
        Object attr = request.getAttribute(ActiveClaim.REQUEST_ATTRIBUTE);
        request.removeAttribute(ActiveClaim.REQUEST_ATTRIBUTE);
        if (!(attr instanceof ActiveClaim claim)) {
            return;
        }
        claim.stopHeartbeat();
        if (claim.isHandled() || !claim.markHandled()) {
            return;
        }

        // Never store a receipt if the handler itself was never invoked (e.g. a later interceptor or
        // argument validation rejected the request).
        if (!claim.wasHandlerInvoked()) {
            releaseSafely(claim);
            return;
        }

        int status = response.getStatus();
        if (ex != null || responseClassifier.classify(status) == ResponseClassifier.Decision.RELEASE) {
            releaseSafely(claim);
            return;
        }

        if (claim.mode() == IdempotencyMode.NON_TRANSACTIONAL) {
            completeNonTransactional(claim, response);
        } else {
            // In TRANSACTIONAL mode, KvitteringInvocableHandlerMethod handles successful commits.
            // Reaching here unhandled means the transaction rolled back (e.g. exception handled by @ExceptionHandler).
            releaseSafely(claim);
        }
    }

    private void completeNonTransactional(ActiveClaim claim, HttpServletResponse response) {
        ContentCachingResponseWrapper wrapper =
                WebUtils.getNativeResponse(response, ContentCachingResponseWrapper.class);
        byte[] body = wrapper != null ? wrapper.getContentAsByteArray() : new byte[0];
        List<StoredHeader> headers = claim.collectAddedHeaders(response, headerFilter);
        StoredResponse stored = new StoredResponse(response.getStatus(), response.getContentType(), headers, body);
        try {
            kvittering.complete(claim.key(), claim.fenceToken(), stored, claim.ttl());
        } catch (ResponseTooLargeException e) {
            // Never release after a successful non-transactional side effect: persist status + headers with empty body.
            LOG.warn(
                    "Non-transactional response body for {} ({} bytes) exceeds limit ({} bytes); "
                            + "storing receipt with empty body to prevent duplicate execution",
                    claim.key(),
                    e.actualBytes(),
                    e.maxBytes());
            StoredResponse truncated = new StoredResponse(response.getStatus(), response.getContentType(), headers, new byte[0]);
            try {
                kvittering.complete(claim.key(), claim.fenceToken(), truncated, claim.ttl());
            } catch (RuntimeException nested) {
                LOG.error(
                        "Failed to store fallback receipt for {} after side effect succeeded; "
                                + "leaving claim locked until lease expiry: {}",
                        claim.key(),
                        nested.getMessage());
            }
        } catch (RuntimeException e) {
            // Do NOT release after a successful 2xx/3xx side effect — releasing would invite duplicate execution.
            LOG.error(
                    "Failed to store non-transactional receipt for {} after side effect succeeded; "
                            + "leaving claim locked until lease expiry: {}",
                    claim.key(),
                    e.getMessage());
        }
    }

    private void releaseSafely(ActiveClaim claim) {
        try {
            kvittering.release(claim.key(), claim.fenceToken());
        } catch (RuntimeException e) {
            LOG.warn("Failed to release idempotency claim {}: {}", claim.key(), e.getMessage());
        }
    }

    private void writeReplay(HttpServletResponse response, StoredResponse stored) throws IOException {
        response.setStatus(stored.status());
        if (stored.contentType() != null) {
            response.setContentType(stored.contentType());
        }
        for (StoredHeader header : stored.headers()) {
            response.addHeader(header.name(), header.value());
        }
        if (!properties.replayHeader().isBlank()) {
            response.setHeader(properties.replayHeader(), "true");
        }
        byte[] body = stored.body();
        if (body.length > 0) {
            response.setContentLength(body.length);
            response.getOutputStream().write(body);
        }
    }

    private byte[] extractRequestBody(HttpServletRequest request) throws IOException {
        BoundedCachingRequestWrapper wrapper =
                WebUtils.getNativeRequest(request, BoundedCachingRequestWrapper.class);
        if (wrapper != null) {
            return wrapper.cachedBody(properties.maxRequestBodyBytes());
        }
        return new byte[0];
    }

    private static @Nullable String readSingleHeader(HttpServletRequest request, String headerName) {
        Enumeration<String> values = request.getHeaders(headerName);
        if (values == null || !values.hasMoreElements()) {
            return null;
        }
        String first = values.nextElement();
        if (values.hasMoreElements()) {
            throw new InvalidIdempotencyKeyException("Multiple " + headerName + " headers are not allowed");
        }
        return first;
    }

    private static void rejectUnsupportedContentType(HttpServletRequest request) {
        @Nullable String contentType = request.getContentType();
        if (contentType == null) {
            return;
        }
        String lower = contentType.toLowerCase(Locale.ROOT);
        if (lower.startsWith(MediaType.APPLICATION_FORM_URLENCODED_VALUE)
                || lower.startsWith("multipart/")) {
            throw new UnsupportedIdempotentMediaTypeException(contentType);
        }
    }

    private static RequestFingerprint computeFingerprint(
            HttpServletRequest request, byte[] body, String[] fingerprintHeaders) {
        RequestFingerprint.Builder builder = RequestFingerprint.builder()
                .method(request.getMethod())
                .path(request.getRequestURI())
                .query(request.getQueryString())
                .body(body);
        if (fingerprintHeaders.length > 0) {
            List<StoredHeader> extra = new ArrayList<>();
            for (String headerName : fingerprintHeaders) {
                String normalized = headerName.toLowerCase(Locale.ROOT);
                Enumeration<String> values = request.getHeaders(headerName);
                while (values != null && values.hasMoreElements()) {
                    extra.add(new StoredHeader(normalized, values.nextElement()));
                }
            }
            builder.headers(extra);
        }
        return builder.build();
    }

    private @Nullable Idempotent findAnnotation(Method method) {
        Object cached = annotationCache.computeIfAbsent(method, m -> {
            Idempotent found = AnnotatedElementUtils.findMergedAnnotation(m, Idempotent.class);
            return found != null ? found : NO_ANNOTATION;
        });
        return cached == NO_ANNOTATION ? null : (Idempotent) cached;
    }

    static Duration parseDuration(String raw, Duration fallback) {
        if (raw.isBlank()) {
            return fallback;
        }
        return DurationStyle.detectAndParse(raw);
    }
}
