package io.github.khopland.kvittering.spring;

/** Decides which response headers are safe to persist and replay on duplicate requests. */
@FunctionalInterface
public interface HeaderFilter {
    boolean shouldStore(String headerName);
}
