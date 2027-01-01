package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.ClaimResult;
import io.github.khopland.kvittering.FingerprintMismatchException;
import io.github.khopland.kvittering.IdempotencyConflictException;
import io.github.khopland.kvittering.IdempotencyKey;
import io.github.khopland.kvittering.InvalidIdempotencyKeyException;
import io.github.khopland.kvittering.Kvittering;
import io.github.khopland.kvittering.RequestFingerprint;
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
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.util.ContentCachingResponseWrapper;
import org.springframework.web.util.WebUtils;

/**
 * Spring MVC {@link HandlerInterceptor} that performs Phase 1 claiming (before {@code @RequestBody}
 * deserialization and {@code @Valid}) and replays completed responses immediately.
 *
 * <p>In {@link IdempotencyMode#NON_TRANSACTIONAL} mode, {@link #afterCompletion} also persists the
 * captured response from {@link ContentCachingResponseWrapper} or releases the claim on retryable failure.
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

        String headerName = annotation.header().isBlank() ? properties.header() : annotation.header();
        @Nullable String rawKey = request.getHeader(headerName);
        if (rawKey == null) {
            if (annotation.required()) {
                throw new InvalidIdempotencyKeyException(headerName + " header is required");
            }
            return true;
        }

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
        @Nullable AutoCloseable heartbeat = annotation.mode() == io.github.khopland.kvittering.IdempotencyMode.NON_TRANSACTIONAL
                ? kvittering.startLeaseHeartbeat(key, claimed.fenceToken(), properties.leaseDuration())
                : null;
        ActiveClaim activeClaim =
                new ActiveClaim(key, claimed.fenceToken(), ttl, annotation.mode(), response, heartbeat);
        request.setAttribute(ActiveClaim.REQUEST_ATTRIBUTE, activeClaim);
        ActiveClaim.bind(activeClaim);
        return true;
    }

    @Override
    public void afterCompletion(
            HttpServletRequest request,
            HttpServletResponse response,
            Object handler,
            @Nullable Exception ex) {
        ActiveClaim.clear();
        Object attr = request.getAttribute(ActiveClaim.REQUEST_ATTRIBUTE);
        if (!(attr instanceof ActiveClaim claim)) {
            return;
        }
        claim.stopHeartbeat();
        if (claim.isHandled() || !claim.markHandled()) {
            return;
        }

        // If an unhandled exception occurred (e.g. validation or server error), release unless status says STORE.
        int status = response.getStatus();
        if (ex != null || responseClassifier.classify(status) == ResponseClassifier.Decision.RELEASE) {
            releaseSafely(claim);
            return;
        }

        // Covers NON_TRANSACTIONAL completion, and TRANSACTIONAL cases where the controller method never ran
        // (e.g., argument validation failed and an @ExceptionHandler mapped it to a cacheable status).
        completeFromResponseWrapper(claim, response);
    }

    private void completeFromResponseWrapper(ActiveClaim claim, HttpServletResponse response) {
        ContentCachingResponseWrapper wrapper =
                WebUtils.getNativeResponse(response, ContentCachingResponseWrapper.class);
        byte[] body = wrapper != null ? wrapper.getContentAsByteArray() : new byte[0];
        List<StoredHeader> headers = collectSafeHeaders(response);
        StoredResponse stored = new StoredResponse(response.getStatus(), response.getContentType(), headers, body);
        try {
            kvittering.complete(claim.key(), claim.fenceToken(), stored, claim.ttl());
        } catch (RuntimeException e) {
            LOG.warn("Failed to store non-transactional idempotency receipt for {}: {}", claim.key(), e.getMessage());
            releaseSafely(claim);
        }
    }

    private void releaseSafely(ActiveClaim claim) {
        try {
            kvittering.release(claim.key(), claim.fenceToken());
        } catch (RuntimeException e) {
            LOG.warn("Failed to release idempotency claim {}: {}", claim.key(), e.getMessage());
        }
    }

    private List<StoredHeader> collectSafeHeaders(HttpServletResponse response) {
        List<StoredHeader> result = new ArrayList<>();
        for (String name : response.getHeaderNames()) {
            if (!headerFilter.shouldStore(name)) {
                continue;
            }
            for (String value : response.getHeaders(name)) {
                result.add(new StoredHeader(name, value));
            }
        }
        return result;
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
            return wrapper.cachedBody();
        }
        return new byte[0];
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

    private static Duration parseDuration(String raw, Duration fallback) {
        if (raw.isBlank()) {
            return fallback;
        }
        return DurationStyle.detectAndParse(raw);
    }
}
