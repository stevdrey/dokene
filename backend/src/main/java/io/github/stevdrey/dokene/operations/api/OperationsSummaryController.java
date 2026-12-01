// ABOUTME: GET /api/operations/summary (issue 502, ADR 0042): a tenant member's own follow-up backlog, the scheduler's
// ABOUTME: last run state and the provider health, in one bounded read that is never cached.
package io.github.stevdrey.dokene.operations.api;

import io.github.stevdrey.dokene.operations.application.OperationsSummaryService;
import io.github.stevdrey.dokene.tenant.application.RequiredPermission;
import io.github.stevdrey.dokene.tenant.domain.TenantPermission;
import java.util.Objects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/operations")
public class OperationsSummaryController {
    private final OperationsSummaryService summaries;

    public OperationsSummaryController(OperationsSummaryService summaries) {
        this.summaries = Objects.requireNonNull(summaries, "Summary service is required");
    }

    @RequiredPermission(TenantPermission.FOLLOWUP_READ)
    @GetMapping("/summary")
    public ResponseEntity<OperationsSummaryResponse> summary() {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                .body(OperationsSummaryResponse.from(summaries.summary()));
    }
}
