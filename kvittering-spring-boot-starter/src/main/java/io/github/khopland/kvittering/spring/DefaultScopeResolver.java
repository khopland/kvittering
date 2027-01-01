package io.github.khopland.kvittering.spring;

import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Default {@link ScopeResolver}: builds {@code <principal>:<METHOD>:<routePattern>} for
 * {@link ScopeMode#PRINCIPAL_AND_ROUTE} or {@code <METHOD>:<routePattern>} for {@link ScopeMode#ROUTE_ONLY}.
 *
 * <p>Uses {@link HttpServletRequest#getUserPrincipal()}, which Spring Security automatically populates via
 * {@code SecurityContextHolderAwareRequestFilter}.
 */
public final class DefaultScopeResolver implements ScopeResolver {

    @Override
    public String resolve(HttpServletRequest request, HandlerMethod handlerMethod, ScopeMode mode) {
        String method = request.getMethod();
        Object patternAttr = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String route = patternAttr instanceof String s && !s.isBlank() ? s : request.getRequestURI();
        if (mode == ScopeMode.ROUTE_ONLY) {
            return method + ":" + route;
        }
        Principal principal = request.getUserPrincipal();
        String principalPart = principal != null && principal.getName() != null && !principal.getName().isBlank()
                ? "user:" + principal.getName()
                : "anonymous";
        return principalPart + ":" + method + ":" + route;
    }
}
