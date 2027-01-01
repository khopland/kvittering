package io.github.khopland.kvittering.spring;

import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Fails fast on startup if {@link Idempotent} is placed on a safe HTTP method ({@code GET}, {@code HEAD},
 * {@code OPTIONS}, or {@code TRACE}).
 */
public final class KvitteringEndpointValidator implements SmartInitializingSingleton {

    private static final Set<RequestMethod> SAFE_METHODS = EnumSet.of(
            RequestMethod.GET, RequestMethod.HEAD, RequestMethod.OPTIONS, RequestMethod.TRACE);

    private final ObjectProvider<RequestMappingHandlerMapping> handlerMappings;

    public KvitteringEndpointValidator(ObjectProvider<RequestMappingHandlerMapping> handlerMappings) {
        this.handlerMappings = handlerMappings;
    }

    @Override
    public void afterSingletonsInstantiated() {
        for (RequestMappingHandlerMapping handlerMapping : handlerMappings) {
            for (Map.Entry<RequestMappingInfo, HandlerMethod> entry : handlerMapping.getHandlerMethods().entrySet()) {
                HandlerMethod handlerMethod = entry.getValue();
                if (!AnnotatedElementUtils.hasAnnotation(handlerMethod.getMethod(), Idempotent.class)) {
                    continue;
                }
                Set<RequestMethod> methods = entry.getKey().getMethodsCondition().getMethods();
                for (RequestMethod method : methods) {
                    if (SAFE_METHODS.contains(method)) {
                        throw new IllegalStateException(
                                "@Idempotent must not be used on safe HTTP method "
                                        + method
                                        + " ("
                                        + handlerMethod.getBeanType().getSimpleName()
                                        + "#"
                                        + handlerMethod.getMethod().getName()
                                        + ")");
                    }
                }
            }
        }
    }
}
