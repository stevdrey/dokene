// ABOUTME: Raised when a summary call exceeds the caller's call budget (issue 502, ADR 0042). It carries only the
// ABOUTME: wait until a unit frees up, which the route answers as Retry-After.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.ratelimit.RetryAfter;
import java.time.Duration;
import java.util.Objects;

public class OperationsRateLimitedException extends RuntimeException {
    private final Duration retryAfter;

    public OperationsRateLimitedException(Duration retryAfter) {
        super("Operations summary call budget exhausted");
        this.retryAfter = Objects.requireNonNull(retryAfter, "Retry delay is required");
    }

    public long retryAfterSeconds() {
        return RetryAfter.seconds(retryAfter);
    }
}
