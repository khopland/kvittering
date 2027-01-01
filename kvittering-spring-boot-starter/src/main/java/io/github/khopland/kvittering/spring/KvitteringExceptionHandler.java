package io.github.khopland.kvittering.spring;

import io.github.khopland.kvittering.FingerprintMismatchException;
import io.github.khopland.kvittering.IdempotencyConflictException;
import io.github.khopland.kvittering.IdempotencyFenceLostException;
import io.github.khopland.kvittering.InvalidIdempotencyKeyException;
import io.github.khopland.kvittering.Kvittering;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Translates Kvittering protocol exceptions into RFC 9457 {@link ProblemDetail} responses matching the
 * IETF {@code Idempotency-Key} draft status codes.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE + 100)
public final class KvitteringExceptionHandler {

    private final Kvittering kvittering;

    public KvitteringExceptionHandler(Kvittering kvittering) {
        this.kvittering = kvittering;
    }

    @ExceptionHandler(InvalidIdempotencyKeyException.class)
    public ResponseEntity<ProblemDetail> handleInvalidKey(InvalidIdempotencyKeyException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
        problem.setType(URI.create("urn:kvittering:problem:invalid-idempotency-key"));
        problem.setTitle("Invalid Idempotency-Key");
        return ResponseEntity.badRequest().body(problem);
    }

    @ExceptionHandler(FingerprintMismatchException.class)
    public ResponseEntity<ProblemDetail> handleFingerprintMismatch(FingerprintMismatchException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
        problem.setType(URI.create("urn:kvittering:problem:fingerprint-mismatch"));
        problem.setTitle("Idempotency-Key Fingerprint Mismatch");
        return ResponseEntity.status(HttpStatus.UNPROCESSABLE_CONTENT).body(problem);
    }

    @ExceptionHandler(IdempotencyConflictException.class)
    public ResponseEntity<ProblemDetail> handleConflict(IdempotencyConflictException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
        problem.setType(URI.create("urn:kvittering:problem:in-progress"));
        problem.setTitle("Idempotent Request In Progress");

        long retryAfterSeconds = 1L;
        Instant leaseUntil = ex.leaseUntil();
        if (leaseUntil != null) {
            long remaining = Duration.between(kvittering.clock().instant(), leaseUntil).toSeconds();
            retryAfterSeconds = Math.max(1L, Math.min(remaining, 30L));
        }
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .header(HttpHeaders.RETRY_AFTER, Long.toString(retryAfterSeconds))
                .body(problem);
    }

    @ExceptionHandler(IdempotencyFenceLostException.class)
    public ResponseEntity<ProblemDetail> handleFenceLost(IdempotencyFenceLostException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(
                HttpStatus.CONFLICT, "Request lease expired before commit; retry with the same Idempotency-Key");
        problem.setType(URI.create("urn:kvittering:problem:lease-expired"));
        problem.setTitle("Idempotency Lease Expired");
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(problem);
    }

    @ExceptionHandler(RequestBodyTooLargeException.class)
    public ResponseEntity<ProblemDetail> handleBodyTooLarge(RequestBodyTooLargeException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.CONTENT_TOO_LARGE, ex.getMessage());
        problem.setType(URI.create("urn:kvittering:problem:request-too-large"));
        problem.setTitle("Request Body Too Large");
        return ResponseEntity.status(HttpStatus.CONTENT_TOO_LARGE).body(problem);
    }

    @ExceptionHandler(UnsupportedIdempotentMediaTypeException.class)
    public ResponseEntity<ProblemDetail> handleUnsupportedMediaType(UnsupportedIdempotentMediaTypeException ex) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.UNSUPPORTED_MEDIA_TYPE, ex.getMessage());
        problem.setType(URI.create("urn:kvittering:problem:unsupported-media-type"));
        problem.setTitle("Unsupported Media Type");
        return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE).body(problem);
    }
}
