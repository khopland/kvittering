package io.github.khopland.kvittering.spring;

/** Decides whether a given HTTP status code should be stored for replay or release the claim for retry. */
@FunctionalInterface
public interface ResponseClassifier {

    enum Decision {
        /** Commit and cache the response for future duplicate requests. */
        STORE,
        /** Release the in-progress lock so the client may retry with the same key. */
        RELEASE
    }

    Decision classify(int httpStatus);
}
