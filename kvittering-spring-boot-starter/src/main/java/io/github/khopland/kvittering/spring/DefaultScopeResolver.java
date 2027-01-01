package io.github.khopland.kvittering.spring;

import jakarta.servlet.http.HttpServletRequest;
import java.security.Principal;
import org.jspecify.annotations.Nullable;
import org.springframework.util.ClassUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

/**
 * Default {@link ScopeResolver}: builds {@code <principal>:<METHOD>:<routePattern>} for
 * {@link ScopeMode#PRINCIPAL_AND_ROUTE} or {@code <METHOD>:<routePattern>} for {@link ScopeMode#ROUTE_ONLY}.
 */
public final class DefaultScopeResolver implements ScopeResolver {

    private static final boolean SPRING_SECURITY_PRESENT = ClassUtils.isPresent(
            "org.springframework.security.core.context.SecurityContextHolder",
            DefaultScopeResolver.class.getClassLoader());

    @Override
    public String resolve(HttpServletRequest request, HandlerMethod handlerMethod, ScopeMode mode) {
        String method = request.getMethod();
        Object patternAttr = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        String route = patternAttr instanceof String s && !s.isBlank() ? s : request.getRequestURI();
        if (mode == ScopeMode.ROUTE_ONLY) {
            return method + ":" + route;
        }
        String principal = resolvePrincipal(request);
        return principal + ":" + method + ":" + route;
    }

    private static String resolvePrincipal(HttpServletRequest request) {
        Principal servletPrincipal = request.getUserPrincipal();
        if (servletPrincipal != null && servletPrincipal.getName() != null && !servletPrincipal.getName().isBlank()) {
            return "user:" + servletPrincipal.getName();
        }
        if (SPRING_SECURITY_PRESENT) {
            @Nullable String secPrincipal = SpringSecurityPrincipalBridge.currentPrincipalName();
            if (secPrincipal != null && !secPrincipal.isBlank()) {
                return "user:" + secPrincipal;
            }
        }
        return "anonymous";
    }

    private static final class SpringSecurityPrincipalBridge {
        private static @Nullable String currentPrincipalName() {
            var context = org.springframework.security.core.context.SecurityContextHolder.getContext();
            var auth = context.getAuthentication();
            if (auth == null || !auth.isAuthenticated()) {
                return null;
            }
            String name = auth.getName();
            return "anonymousUser".equals(name) ? null : name;
        }
    }
}
