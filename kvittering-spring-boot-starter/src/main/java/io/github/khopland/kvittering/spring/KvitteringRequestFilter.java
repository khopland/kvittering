package io.github.khopland.kvittering.spring;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * Wraps mutating HTTP requests with {@link BoundedCachingRequestWrapper} and {@link ContentCachingResponseWrapper}
 * so Kvittering can fingerprint request bodies and capture responses in {@code NON_TRANSACTIONAL} mode.
 */
public final class KvitteringRequestFilter extends OncePerRequestFilter {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final int maxRequestBodyBytes;

    public KvitteringRequestFilter(int maxRequestBodyBytes) {
        this.maxRequestBodyBytes = maxRequestBodyBytes;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return SAFE_METHODS.contains(request.getMethod());
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {
        BoundedCachingRequestWrapper wrappedRequest =
                request instanceof BoundedCachingRequestWrapper existing
                        ? existing
                        : new BoundedCachingRequestWrapper(request, maxRequestBodyBytes);
        ContentCachingResponseWrapper wrappedResponse =
                response instanceof ContentCachingResponseWrapper existing
                        ? existing
                        : new ContentCachingResponseWrapper(response);
        try {
            filterChain.doFilter(wrappedRequest, wrappedResponse);
        } finally {
            wrappedResponse.copyBodyToResponse();
        }
    }
}
