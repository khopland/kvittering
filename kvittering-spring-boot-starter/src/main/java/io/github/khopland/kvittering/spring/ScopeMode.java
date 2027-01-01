package io.github.khopland.kvittering.spring;

/** Controls how the idempotency scope key is constructed for an endpoint. */
public enum ScopeMode {
    /** Scopes keys by authenticated principal + HTTP method + route pattern (prevents cross-user replay). */
    PRINCIPAL_AND_ROUTE,
    /** Scopes keys by HTTP method + route pattern only (useful for unauthenticated or signed webhook endpoints). */
    ROUTE_ONLY
}
