// ABOUTME: Call budget of the operations summary route per tenant and per member (issue 502, ADR 0042), so a
// ABOUTME: dashboard left open or a member in a loop cannot load the database. State is in memory, per instance.
package io.github.stevdrey.dokene.operations.application;

import io.github.stevdrey.dokene.ratelimit.ActorCallBudget;
import io.github.stevdrey.dokene.ratelimit.CallLimits;
import io.github.stevdrey.dokene.tenant.domain.IdentityId;
import io.github.stevdrey.dokene.tenant.domain.TenantId;
import java.time.Clock;
import java.time.Duration;
import java.util.Objects;
import org.springframework.stereotype.Component;

@Component
public class OperationsSummaryLimiter {
    private final ActorCallBudget<TenantId, IdentityId> budget;
    private final OperationsTelemetry telemetry;

    public OperationsSummaryLimiter(OperationsProperties properties, OperationsTelemetry telemetry, Clock clock) {
        OperationsProperties.Summary summary = Objects.requireNonNull(properties, "Properties are required").summary();
        this.budget = new ActorCallBudget<>(new CallLimits(summary.tenantCallsPerMinute(),
                summary.actorCallsPerMinute(), Duration.ofMinutes(1)), clock);
        this.telemetry = Objects.requireNonNull(telemetry, "Telemetry is required");
    }

    /**
     * Admits one summary call and spends one unit at both levels.
     *
     * @throws OperationsRateLimitedException when the tenant or the member has no unit left
     */
    public void admit(TenantId tenant, IdentityId identity) {
        budget.admit(tenant, identity, refusal -> {
            telemetry.summaryRefused();
            return new OperationsRateLimitedException(refusal.retryAfter());
        });
    }
}
