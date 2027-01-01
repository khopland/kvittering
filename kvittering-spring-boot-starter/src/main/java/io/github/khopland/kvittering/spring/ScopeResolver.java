package io.github.khopland.kvittering.spring;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.method.HandlerMethod;

/** Resolves the scope portion of {@link io.github.khopland.kvittering.IdempotencyKey} for an HTTP request. */
@FunctionalInterface
public interface ScopeResolver {
    String resolve(HttpServletRequest request, HandlerMethod handlerMethod, ScopeMode mode);
}
