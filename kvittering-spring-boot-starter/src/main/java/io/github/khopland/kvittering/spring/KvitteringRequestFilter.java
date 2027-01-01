package io.github.khopland.kvittering.spring;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Objects;
import java.util.Set;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/**
 * Wraps only non-safe HTTP requests that actually carry the configured idempotency header, so unrelated
 * endpoints (including async, streaming, and large-upload POSTs) pass through untouched.
 */
public final class KvitteringRequestFilter extends OncePerRequestFilter {

    private static final Set<String> SAFE_METHODS = Set.of("GET", "HEAD", "OPTIONS", "TRACE");

    private final String headerName;

    public KvitteringRequestFilter(String headerName) {
        this.headerName = Objects.requireNonNull(headerName, "headerName");
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return SAFE_METHODS.contains(request.getMethod()) || request.getHeader(headerName) == null;
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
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
                        : new BoundedCachingRequestWrapper(request);
        ContentCachingResponseWrapper wrappedResponse =
                response instanceof ContentCachingResponseWrapper existing
                        ? existing
                        : new ContentCachingResponseWrapper(response);
        try {
            filterChain.doFilter(wrappedRequest, wrappedResponse);
        } finally {
            if (!wrappedRequest.isAsyncStarted()) {
                wrappedResponse.copyBodyToResponse();
            }
        }
    }
}
