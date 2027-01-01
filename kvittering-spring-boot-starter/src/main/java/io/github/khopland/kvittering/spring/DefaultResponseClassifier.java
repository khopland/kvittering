package io.github.khopland.kvittering.spring;

/**
 * Default {@link ResponseClassifier}:
 *
 * <ul>
 *   <li>{@code 2xx} and {@code 3xx}: {@link Decision#STORE}
 *   <li>{@code 401}, {@code 403}, {@code 429}, {@code 5xx}: {@link Decision#RELEASE} (retryable)
 *   <li>Other {@code 4xx}: {@link Decision#STORE} if {@code cacheClientErrors} is {@code true}, else {@link Decision#RELEASE}
 * </ul>
 */
public final class DefaultResponseClassifier implements ResponseClassifier {

    private final boolean cacheClientErrors;

    public DefaultResponseClassifier(boolean cacheClientErrors) {
        this.cacheClientErrors = cacheClientErrors;
    }

    @Override
    public Decision classify(int httpStatus) {
        if (httpStatus >= 200 && httpStatus < 400) {
            return Decision.STORE;
        }
        if (httpStatus == 401 || httpStatus == 403 || httpStatus == 429 || httpStatus >= 500) {
            return Decision.RELEASE;
        }
        if (httpStatus >= 400 && httpStatus < 500) {
            return cacheClientErrors ? Decision.STORE : Decision.RELEASE;
        }
        return Decision.RELEASE;
    }
}
