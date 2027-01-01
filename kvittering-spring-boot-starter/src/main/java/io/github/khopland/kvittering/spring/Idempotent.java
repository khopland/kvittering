package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.IdempotencyMode;
import io.github.khopland.kvittering.OnConcurrent;
import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Marks a Spring MVC controller handler method as idempotent using Postgres-backed receipts.
 *
 * <p>In the default {@link IdempotencyMode#TRANSACTIONAL} mode, the handler runs inside a database
 * transaction and the completed receipt commits on the same JDBC connection as domain writes.
 */
@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Documented
public @interface Idempotent {

    /**
     * Request header carrying the idempotency key. Empty falls back to {@code kvittering.header}
     * (default {@code Idempotency-Key}).
     */
    String header() default "";

    /**
     * Whether the header is required. When {@code true}, requests missing the header fail with 400 Bad Request;
     * when {@code false}, requests without the header pass through without idempotency tracking.
     */
    boolean required() default true;

    /**
     * How long a completed receipt is retained (e.g. {@code "24h"}, {@code "30m"}, {@code "PT1H"}).
     * Empty falls back to {@code kvittering.default-ttl}.
     */
    String ttl() default "";

    /** What to do if another request with the same key is still in progress. */
    OnConcurrent onConcurrent() default OnConcurrent.CONFLICT;

    /**
     * Maximum time to wait when {@link #onConcurrent()} is {@link OnConcurrent#WAIT} (e.g. {@code "5s"}).
     * Empty falls back to {@code kvittering.default-wait-timeout}.
     */
    String waitTimeout() default "";

    /** Controls whether receipt storage commits atomically inside a database transaction with the handler. */
    IdempotencyMode mode() default IdempotencyMode.TRANSACTIONAL;

    /** Controls whether the key scope includes the authenticated principal. */
    ScopeMode scope() default ScopeMode.PRINCIPAL_AND_ROUTE;

    /** Additional request header names to include in the request fingerprint (case-insensitive). */
    String[] fingerprintHeaders() default {};
}
