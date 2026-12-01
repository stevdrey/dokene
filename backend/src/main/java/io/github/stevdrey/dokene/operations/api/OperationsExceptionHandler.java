// ABOUTME: Error answers of the operations summary route (issue 502, ADR 0042): 403, 429 with Retry-After and 500,
// ABOUTME: always with an empty body, so no failure text, identifier or budget detail reaches the caller.
package io.github.stevdrey.dokene.operations.api;

import io.github.stevdrey.dokene.database.DatabaseUnavailability;
import io.github.stevdrey.dokene.http.UnexpectedFailures;
import io.github.stevdrey.dokene.operations.application.OperationsRateLimitedException;
import io.github.stevdrey.dokene.tenant.application.TenantAccessDeniedException;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Objects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice(assignableTypes = OperationsSummaryController.class)
public class OperationsExceptionHandler {
    private final DatabaseUnavailability databaseUnavailability;

    public OperationsExceptionHandler(DatabaseUnavailability databaseUnavailability) {
        this.databaseUnavailability = Objects.requireNonNull(databaseUnavailability);
    }

    @ExceptionHandler(TenantAccessDeniedException.class)
    ResponseEntity<Void> forbidden() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
    }

    @ExceptionHandler(OperationsRateLimitedException.class)
    ResponseEntity<Void> rateLimited(OperationsRateLimitedException throttled) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .header(HttpHeaders.RETRY_AFTER, String.valueOf(throttled.retryAfterSeconds())).build();
    }

    /**
     * The last resort: an empty 500 with only classes and frames logged, or a rethrow for what something else already
     * answers (a database outage, Spring's own errors), as {@link UnexpectedFailures#claim} decides.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<Void> unexpected(Exception failure, HttpServletResponse response) throws Exception {
        if (!UnexpectedFailures.claim(failure, response, databaseUnavailability::isCause)) {
            throw failure;
        }
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
    }
}
